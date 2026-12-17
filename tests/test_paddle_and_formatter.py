import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import numpy as np

from tts_reader import paddle_ocr, speaker, text_formatter, translator, tray
from tts_reader.config import AppConfig, read_config, validate_config, write_config
from tts_reader.ui_host import TkUiHost


class TestTextFormatter(unittest.TestCase):
    def test_clean_single_line_strips_urls_markdown_citations_and_emojis(self):
        raw = "### 🔥 核心方案：参考 https://example.com/docs/v1 及 **重要说明**[1,2]，价格 ¥9.9，温度 25℃，版本 v0.3.7。1"
        cleaned = text_formatter.clean_single_line(raw)
        self.assertNotIn("https://", cleaned)
        self.assertNotIn("###", cleaned)
        self.assertNotIn("**", cleaned)
        self.assertNotIn("🔥", cleaned)
        self.assertNotIn("[1,2]", cleaned)
        self.assertTrue(cleaned.endswith("v0.3.7。"))
        self.assertIn("¥9.9", cleaned)
        self.assertIn("25℃", cleaned)
        self.assertIn("v0.3.7", cleaned)

    def test_clean_single_line_converts_list_number_dots_without_breaking_decimals(self):
        self.assertEqual(
            text_formatter.clean_single_line("1.向内推广已验证的AI实践。"),
            "1、向内推广已验证的AI实践。",
        )
        self.assertEqual(
            text_formatter.clean_single_line("2. 上线通用类四大职能管理智能体。"),
            "2、上线通用类四大职能管理智能体。",
        )
        self.assertEqual(
            text_formatter.clean_single_line("定位：1.迭代现有系统，提升 1.5 倍效率，版本 v0.3.7，价格 ¥9.9，圆周率 3.14。"),
            "定位：1、迭代现有系统，提升 1.5 倍效率，版本 v0.3.7，价格 ¥9.9，圆周率 3.14。",
        )

    def test_clean_single_line_skips_pure_divider_and_url_only_lines(self):
        self.assertEqual(text_formatter.clean_single_line("------------"), "")
        self.assertEqual(text_formatter.clean_single_line("|---|---|"), "")
        self.assertEqual(text_formatter.clean_single_line("https://github.com/liweimin/tts_tool"), "")

    def test_clean_spoken_text_removes_fenced_code_and_preserves_paragraphs(self):
        raw = "第一段介绍：\n```python\nprint('hello')\n```\n1.第二段继续[3]，保留 100% 与 3.14。"
        cleaned = text_formatter.clean_spoken_text(raw)
        self.assertNotIn("print", cleaned)
        self.assertNotIn("[3]", cleaned)
        self.assertIn("第一段介绍：", cleaned)
        self.assertIn("1、第二段继续，保留 100% 与 3.14。", cleaned)

    def test_join_ocr_lines_separates_bold_heading_and_merges_wrapped_body(self):
        lines = [
            text_formatter.OcrLine("年度重点目标", v_bounds=(10, 34), h_bounds=(20, 170), ink_density=0.44),
            text_formatter.OcrLine("围绕业务场景落地十六个智能体应用并在集团内", v_bounds=(44, 68), h_bounds=(20, 480), ink_density=0.25),
            text_formatter.OcrLine("部实现规模化推广与复制。", v_bounds=(76, 100), h_bounds=(20, 290), ink_density=0.25),
        ]
        joined = text_formatter.join_ocr_lines(lines)
        self.assertEqual(
            joined,
            "年度重点目标\n围绕业务场景落地十六个智能体应用并在集团内部实现规模化推广与复制。",
        )


class TestParagraphTranslator(unittest.TestCase):
    def test_short_english_title_and_acronym_protection(self):
        self.assertTrue(translator.is_english_paragraph("Quick Start"))
        self.assertTrue(translator.is_english_paragraph("Welcome to Chrome"))
        self.assertFalse(translator.is_english_paragraph("PDF"))
        self.assertFalse(translator.is_english_paragraph("AI"))
        self.assertFalse(translator.is_english_paragraph("财务系统（SAP、财务中台、BPC）适配财务报表调整。"))

    def test_translate_mixed_text_only_translates_english_paragraphs(self):
        mixed = "第一段中文包含 SAP 和 agent 不应该被翻译。\nQuick Start Guide for Developers\n第三段也是中文。"
        with mock.patch.object(translator, "translate_to_chinese", return_value="开发者快速入门指南") as mocked:
            out, changed = translator.translate_mixed_text(mixed)
            self.assertTrue(changed)
            mocked.assert_called_once()
            self.assertEqual(
                out,
                "第一段中文包含 SAP 和 agent 不应该被翻译。\n开发者快速入门指南\n第三段也是中文。",
            )


class TestPaddleOcrAndStreaming(unittest.TestCase):
    def test_detect_boxes_and_superscript_filter(self):
        scores = np.zeros((60, 160), dtype=np.float32)
        scores[20:40, 10:110] = 0.9  # main text box (h=20)
        scores[18:26, 114:124] = 0.9  # raised superscript box (h=8 <= 12, upper half)
        boxes = paddle_ocr.detect_boxes_from_score_map(scores)
        self.assertEqual(len(boxes), 2)
        filtered = paddle_ocr.filter_raised_superscript_boxes(boxes)
        self.assertEqual(len(filtered), 1)
        self.assertEqual(filtered[0].width, 100)

    def test_decode_ctc_collapses_repeats_and_blanks(self):
        alphabet = ["你", "好", "A", "I"]
        tokens = np.array([[0, 1, 1, 0, 2, 3, 3, 4, 0]], dtype=np.int64)
        self.assertEqual(paddle_ocr.decode_ctc(tokens, alphabet), "你好AI")

    def test_lazy_load_streaming_and_idle_auto_unload(self):
        engine = paddle_ocr.PaddleOcrEngine(idle_unload_sec=0.35)
        self.assertFalse(engine.is_loaded)
        if not engine.is_available():
            self.skipTest("PP-OCRv5 models not staged")

        from PIL import Image, ImageDraw

        img = Image.new("RGB", (480, 160), (255, 255, 255))
        draw = ImageDraw.Draw(img)
        draw.text((20, 20), "1. Hello AI 2026 streaming check.", fill=(0, 0, 0))
        draw.text((20, 70), "2. Second line for pipeline test.", fill=(0, 0, 0))
        draw.text((20, 120), "3. Third line finishes cleanly.", fill=(0, 0, 0))

        chunks: list[str] = []
        text = engine.recognize_streaming(img, on_chunk=chunks.append)
        self.assertTrue(engine.is_loaded)
        self.assertIsNotNone(text)
        self.assertGreaterEqual(len(chunks), 1)
        self.assertIn("2026", text)

        # Wait past idle_unload_sec to verify RAM auto-release
        time.sleep(0.7)
        self.assertFalse(engine.is_loaded)

    def test_speaker_chunk_splitter_prefers_sentence_boundaries(self):
        long_text = (
            "第一句简短测试内容，确保首句快速输出。"
            "第二句继续补充一些测试说明文字，验证切分逻辑是否在标点处断开。"
            "第三句再追加更长的一段话用于检查多段切分效果，确认不会把句子硬生生截断在半中间。"
        )
        chunks = speaker._split_speech_chunks(long_text, first_max=40, next_max=60, min_tail_chars=15)
        self.assertGreaterEqual(len(chunks), 2)
        self.assertTrue(chunks[0].endswith("。"))
        self.assertEqual("".join(chunks), long_text)

    def test_speaker_chunk_splitter_avoids_orphan_last_sentence_and_short_splits(self):
        # 147-char selection (<=240 single_shot_max) stays in 1 single request
        medium = "愿将今日共读的一点清明，回向所有为了生活而奔波的人。" * 6
        self.assertEqual(len(speaker._split_speech_chunks(medium, single_shot_max=240)), 1)
        # Streaming chunk slightly over 120 chars (147 chars) merges short tail (<55 chars) into 1 chunk
        self.assertEqual(len(speaker._split_speech_chunks(medium, first_max=120, next_max=280, min_tail_chars=55)), 1)


class TestConfigAndNativeTray(unittest.TestCase):
    def test_ocr_engine_config_roundtrip_and_validation(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg_path = Path(tmp) / "config.json"
            cfg = AppConfig(ocr_engine="windows")
            validate_config(cfg)
            write_config(cfg, cfg_path)
            loaded = read_config(cfg_path)
            self.assertEqual(loaded.ocr_engine, "windows")

            with self.assertRaises(ValueError):
                validate_config(AppConfig(ocr_engine="invalid_ocr"))

    def test_tray_speed_labels_and_menu_mutation(self):
        self.assertEqual(tray._speed_summary_label(144), "语速 (0.8x)")
        self.assertEqual(tray._speed_summary_label(180), "语速 (1.0x)")
        self.assertEqual(tray._speed_summary_label(216), "语速 (1.2x)")
        self.assertEqual(tray._speed_summary_label(270), "语速 (1.5x)")
        self.assertEqual(tray._closest_speed_preset(210), 216)

        state = {"cfg": AppConfig()}

        def _update(new_cfg: AppConfig) -> tuple[bool, str]:
            state["cfg"] = new_cfg
            return True, "ok"

        icon = tray.TrayIcon(
            get_config=lambda: state["cfg"],
            on_update_config=_update,
            on_replay=lambda: None,
            on_read_screenshot=lambda: None,
            on_open_config=lambda: None,
            on_reload_config=lambda: None,
            on_open_logs=lambda: None,
            on_open_screenshot_dir=lambda: None,
            on_exit=lambda: None,
        )
        menu = icon._build_menu()
        self.assertIsNotNone(menu)
        icon._mutate_config(tts_rate=216, enable_auto_translation=False)
        self.assertEqual(state["cfg"].tts_rate, 216)
        self.assertFalse(state["cfg"].enable_auto_translation)

    def test_tk_ui_host_starts_and_stops_cleanly(self):
        host = TkUiHost()
        host.start()
        try:
            done = threading.Event()
            host.post(lambda _r: done.set())
            self.assertTrue(done.wait(timeout=3.0))
        finally:
            host.stop()


if __name__ == "__main__":
    unittest.main()
