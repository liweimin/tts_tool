import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import numpy as np
from PIL import Image, ImageDraw

from tts_reader import app as app_mod
from tts_reader import highlight_aligner as ha
from tts_reader import paddle_ocr, text_formatter
from tts_reader.config import AppConfig, read_config, write_config
from tts_reader.overlay import HighlightReadingOverlay
from tts_reader.ui_host import TkUiHost


class TestHighlightAlignerAndMapping(unittest.TestCase):
    def test_clean_single_line_with_boxes_preserves_1to1_alignment(self):
        raw = "1.参考 https://example.com 核心说明[1]，效果提升 1.5 倍。"
        raw_boxes = [ha.TextBox(i * 10.0, 100.0, (i + 1) * 10.0, 124.0) for i in range(len(raw))]
        cleaned, boxes = text_formatter.clean_single_line_with_boxes(raw, raw_boxes)
        self.assertEqual(len(cleaned), len(boxes))
        self.assertIn("1、参考", cleaned)
        self.assertNotIn("https://", cleaned)
        self.assertNotIn("[1]", cleaned)
        self.assertIn("1.5", cleaned)
        # Verify character '核' still points to its original x coordinate in raw
        orig_idx = raw.index("核")
        new_idx = cleaned.index("核")
        self.assertEqual(boxes[new_idx], raw_boxes[orig_idx])

    def test_join_ocr_lines_with_boxes_and_clause_boxes(self):
        t1 = "年度重点目标"
        t2 = "围绕业务场景落地十六个智能体应用，"
        t3 = "并在集团内部实现规模化推广与复制。"
        lines = [
            text_formatter.OcrLine(
                text=t1,
                v_bounds=(10, 34),
                h_bounds=(20, 160),
                ink_density=0.45,
                char_boxes=[ha.TextBox(20.0 + i * 20, 10.0, 40.0 + i * 20, 34.0) for i in range(len(t1))],
            ),
            text_formatter.OcrLine(
                text=t2,
                v_bounds=(44, 68),
                h_bounds=(20, 480),
                ink_density=0.25,
                char_boxes=[ha.TextBox(20.0 + i * 20, 44.0, 40.0 + i * 20, 68.0) for i in range(len(t2))],
            ),
            text_formatter.OcrLine(
                text=t3,
                v_bounds=(76, 100),
                h_bounds=(20, 360),
                ink_density=0.25,
                char_boxes=[ha.TextBox(20.0 + i * 20, 76.0, 40.0 + i * 20, 100.0) for i in range(len(t3))],
            ),
        ]
        doc = text_formatter.join_ocr_lines_with_boxes(lines)
        self.assertEqual(len(doc.text), len(doc.char_boxes))
        self.assertEqual(len(doc.text), len(doc.line_indices))

        clauses = ha.build_clauses_for_document(doc)
        self.assertEqual(len(clauses), 3)
        self.assertEqual(clauses[0].text, "年度重点目标")
        self.assertEqual(clauses[1].text, "围绕业务场景落地十六个智能体应用，")
        self.assertEqual(clauses[2].text, "并在集团内部实现规模化推广与复制。")
        self.assertEqual(len(clauses[0].boxes), 1)
        self.assertAlmostEqual(clauses[0].boxes[0].top, 10.0)
        self.assertAlmostEqual(clauses[2].boxes[0].top, 76.0)

    def test_word_boundary_alignment_and_cue_lookup(self):
        clauses = [
            ha.HighlightClause(0, 8, "第一句测试内容，", [ha.TextBox(10, 10, 180, 34)]),
            ha.HighlightClause(8, 16, "第二句紧接着读。", [ha.TextBox(10, 42, 180, 66)]),
        ]
        timings = [
            ha.WordTiming("第一句", 0, 600),
            ha.WordTiming("测试内容", 600, 900),
            ha.WordTiming("第二句", 1600, 600),
            ha.WordTiming("紧接着读", 2200, 900),
        ]
        cues = ha.align_clauses_with_word_boundaries(clauses, [0, 1], timings, total_duration_ms=3200)
        self.assertEqual(len(cues), 2)
        self.assertEqual(cues[0].start_ms, 0)
        self.assertEqual(cues[1].start_ms, 1600)
        self.assertEqual(ha.find_cue_at_ms(cues, 800).global_clause_index, 0)
        self.assertEqual(ha.find_cue_at_ms(cues, 1750).global_clause_index, 1)

    def test_hit_test_clause_and_translated_cues(self):
        interactive = [
            ha.InteractiveClause(0, 0, 0, "First sentence.", [ha.TextBox(100, 200, 320, 226)]),
            ha.InteractiveClause(1, 0, 1, "Second sentence.", [ha.TextBox(100, 240, 340, 266)]),
        ]
        self.assertEqual(ha.hit_test_clause(interactive, 150, 212).global_index, 0)
        self.assertEqual(ha.hit_test_clause(interactive, 150, 250).global_index, 1)
        # Outside all boxes
        self.assertIsNone(ha.hit_test_clause(interactive, 50, 50))

        orig_clauses = [
            ha.HighlightClause(0, 15, "First sentence.", [ha.TextBox(100, 200, 320, 226)]),
            ha.HighlightClause(16, 32, "Second sentence.", [ha.TextBox(100, 240, 340, 266)]),
        ]
        cues = ha.build_translated_clause_cues(orig_clauses, [0, 1], total_duration_ms=2000)
        self.assertEqual(len(cues), 2)
        self.assertEqual(cues[0].start_ms, 0)
        self.assertGreater(cues[1].start_ms, 500)

    def test_paddle_ctc_char_boxes_with_crop_offset(self):
        engine = paddle_ocr.PaddleOcrEngine(idle_unload_sec=0)
        if not engine.is_available():
            self.skipTest("PP-OCRv5 models not staged")

        img = Image.new("RGB", (460, 110), (255, 255, 255))
        draw = ImageDraw.Draw(img)
        draw.text((20, 24), "1. Hello AI 2026.", fill=(0, 0, 0))
        draw.text((20, 68), "2. Click to jump.", fill=(0, 0, 0))

        offset_x, offset_y = 300, 150
        emitted: list[ha.OcrDocument] = []
        doc = engine.recognize_document_streaming(
            img,
            crop_origin=(offset_x, offset_y),
            on_doc_chunk=emitted.append,
        )
        engine.unload()

        self.assertIsNotNone(doc)
        self.assertGreaterEqual(len(emitted), 1)
        clauses = ha.build_clauses_for_document(doc)
        self.assertGreaterEqual(len(clauses), 1)
        # Every clause box must be shifted into full-screen coordinates (>= offset)
        for clause in clauses:
            self.assertTrue(clause.boxes)
            for box in clause.boxes:
                self.assertGreaterEqual(box.left, offset_x - 2)
                self.assertGreaterEqual(box.top, offset_y - 2)

    def test_config_highlight_flag_roundtrip(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "config.json"
            write_config(AppConfig(enable_screenshot_highlight=False), p)
            loaded = read_config(p)
            self.assertFalse(loaded.enable_screenshot_highlight)

    def test_highlight_overlay_renders_strips_fast_and_closes_cleanly(self):
        host = TkUiHost()
        host.start()
        try:
            ov = HighlightReadingOverlay(
                ui_host=host,
                on_crop_confirmed=lambda _img, _orig, _o: None,
                on_cancel_selection=lambda: None,
                on_toggle_pause=lambda: None,
                on_jump_clause=lambda _idx: None,
                on_step_clause=lambda _d: None,
                on_dismiss=lambda: None,
            )
            fake_screen = Image.new("RGB", (800, 600), (245, 245, 245))
            ov._full_image = fake_screen
            ov._virtual_left, ov._virtual_top = 0, 0
            ov._virtual_width, ov._virtual_height = 800, 600
            ov._scale_x, ov._scale_y = 1.0, 1.0

            done = threading.Event()
            timings: dict[str, float] = {}

            def _ui_exercise(root):
                ov._open_selection_on_ui(root)
                ov._enter_frozen_reading_mode(
                    crop_bitmap_rect=(100, 100, 700, 500),
                    crop_canvas_rect=(100, 100, 700, 500),
                    cropped=fake_screen.crop((100, 100, 700, 500)),
                )
                t0 = time.perf_counter()
                ov._render_highlight_on_ui([ha.TextBox(120, 140, 620, 172)], paused=False)
                ov._render_highlight_on_ui([ha.TextBox(120, 180, 540, 212)], paused=True)
                timings["render_ms"] = (time.perf_counter() - t0) * 1000.0
                ov._destroy_on_ui()
                done.set()

            host.post(_ui_exercise)
            self.assertTrue(done.wait(timeout=4.0))
            self.assertLess(timings["render_ms"], 100.0)
        finally:
            host.stop()

    def test_esc_stop_detector_ignores_stale_press_and_stops_on_fresh_esc(self):
        fake_app = object.__new__(app_mod.ReaderApp)
        fake_app._esc_armed = False
        stopped_sources: list[str] = []

        class _FakeSpeaker:
            is_speaking = False

        fake_app._speaker = _FakeSpeaker()
        fake_app._stop_current_speech = lambda source="manual": stopped_sources.append(source)

        with mock.patch.object(app_mod._USER32, "GetAsyncKeyState") as mock_key:
            # 1. Not speaking -> never queries key state
            self.assertFalse(fake_app._poll_esc_stop_if_speaking())
            mock_key.assert_not_called()

            # 2. Speech starts with stale pre-speech LSB bit (0x0001) -> drains stale bit, arms, does NOT stop
            fake_app._speaker.is_speaking = True
            mock_key.return_value = 0x0001
            self.assertTrue(fake_app._poll_esc_stop_if_speaking())
            self.assertTrue(fake_app._esc_armed)
            self.assertEqual(stopped_sources, [])

            # 3. Still speaking, no Esc pressed -> stays armed, does NOT stop
            mock_key.return_value = 0x0000
            self.assertTrue(fake_app._poll_esc_stop_if_speaking())
            self.assertEqual(stopped_sources, [])

            # 4. Fresh Esc pressed while speaking (0x8001) -> immediately stops speech & disarms
            mock_key.return_value = 0x8001
            self.assertFalse(fake_app._poll_esc_stop_if_speaking())
            self.assertFalse(fake_app._esc_armed)
            self.assertEqual(stopped_sources, ["esc_key"])


if __name__ == "__main__":
    unittest.main()
