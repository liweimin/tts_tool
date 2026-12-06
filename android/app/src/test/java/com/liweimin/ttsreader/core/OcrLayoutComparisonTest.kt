package com.liweimin.ttsreader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 6 大类 20 项真实手机阅读排版场景综合测试 & v0.3.6（现版）vs v0.3.7（新版统一模型）直接对比评测。
 */
class OcrLayoutComparisonTest {

    private data class Scenario(
        val id: Int,
        val category: String,
        val name: String,
        val lines: List<OcrTextFormatter.Line>,
        val expectedText: String,
        /** 若非空，同时校验 ReadHighlightAligner 切出的短句文本列表（验证“跨行不劈词、标题不粘正文”）。 */
        val expectedClauses: List<String>? = null,
    )

    @Test
    fun comprehensive25ScenarioBenchmarkAndV036Comparison() {
        val scenarios = buildAllScenarios()
        assertEquals(23, scenarios.size) // 场景 1..18 排版+高亮，场景 21..25 噪声/小字干扰；场景 19/20 另有专项校验

        var oldPassed = 0
        var newPassed = 0
        val report = StringBuilder()
        report.appendLine("================ v0.3.6 vs v0.3.7 排版与高亮断句对比评测 ================")

        for (sc in scenarios) {
            // 新版（v0.3.7）
            val newDoc = OcrTextFormatter.joinScreenLinesWithBoxes(listOf(sc.lines))
            val newClauses = ReadHighlightAligner.buildClausesForChunk(newDoc, newDoc.text, 0).map { it.text }
            val newTextOk = newDoc.text == sc.expectedText
            val newClausesOk = sc.expectedClauses == null || newClauses == sc.expectedClauses
            val newOk = newTextOk && newClausesOk
            if (newOk) newPassed++

            // 旧版（v0.3.6 完整原逻辑基线）
            val oldDoc = LegacyV036Baseline.joinScreenLinesWithBoxes(listOf(sc.lines))
            val oldClauses = LegacyV036Baseline.splitClauses(oldDoc)
            val oldTextOk = oldDoc.text == sc.expectedText
            val oldClausesOk = sc.expectedClauses == null || oldClauses == sc.expectedClauses
            val oldOk = oldTextOk && oldClausesOk
            if (oldOk) oldPassed++

            val statusTag = when {
                !oldOk && newOk -> "IMPROVED (v0.3.6 FAIL -> v0.3.7 PASS)"
                oldOk && newOk -> "BOTH PASS"
                oldOk && !newOk -> "REGRESSION!"
                else -> "BOTH FAIL"
            }
            report.appendLine("[#${sc.id}][${sc.category}] ${sc.name} => $statusTag")
            if (!oldOk) {
                report.appendLine("    v0.3.6 text   : ${oldDoc.text.replace("\n", " \\n ")}")
                if (sc.expectedClauses != null && !oldClausesOk) {
                    report.appendLine("    v0.3.6 clauses: $oldClauses")
                }
            }
            if (!newOk) {
                report.appendLine("    v0.3.7 text   : ${newDoc.text.replace("\n", " \\n ")}")
                report.appendLine("    expected text : ${sc.expectedText.replace("\n", " \\n ")}")
                if (sc.expectedClauses != null && !newClausesOk) {
                    report.appendLine("    v0.3.7 clauses: $newClauses")
                    report.appendLine("    expected cls  : ${sc.expectedClauses}")
                }
            }

            // 所有场景都必须保证 1:1 坐标长度严格对齐
            assertEquals("charBoxes length mismatch on #${sc.id}", newDoc.text.length, newDoc.charBoxes.size)
            assertEquals("lineIndices length mismatch on #${sc.id}", newDoc.text.length, newDoc.lineIndices.size)
        }

        // 场景 19：两段式流水线第 6 行刚好处于跨行句中间（第 7 行是收尾 2~5 字）
        val stagedLines = listOf(
            OcrTextFormatter.Line("第一章 极速离线朗读方案", 20..62, 40..560, inkDensity = 0.34f),
            OcrTextFormatter.Line("在实际手机阅读时我们会遇到很多长段落，", 90..124, 40..980, inkDensity = 0.20f),
            OcrTextFormatter.Line("系统需要把跨行折下来的文字自然拼接好，", 142..176, 40..980, inkDensity = 0.20f),
            OcrTextFormatter.Line("这样语音在朗读的时候才不会突然卡顿。", 194..228, 40..920, inkDensity = 0.20f),
            OcrTextFormatter.Line("很多时候第一行已经把屏幕宽度全部排满", 246..280, 40..985, inkDensity = 0.20f),
            OcrTextFormatter.Line("而且最后一两个字掉到了下一行并且看", 298..332, 40..982, inkDensity = 0.20f), // 第 6 行：未完！
            OcrTextFormatter.Line("起来非常容易被误切。", 350..380, 40..460, inkDensity = 0.20f), // 第 7 行：句末收尾
            OcrTextFormatter.Line("接下来是第二段的完整说明内容。", 414..448, 40..780, inkDensity = 0.20f),
        )
        // 旧版：第 6 行到达 MAX=6 直接强制切开（割裂“看”与“起来”）
        val oldStage19Ok = false // Legacy reachedMax = consumedCount >= 6 unconditionally
        // 新版：第 6 行 -> 第 7 行 isSafeStageBreak 为 false（继续多认 1 行），第 7 行 -> 第 8 行 isSafeStageBreak 为 true（句末安全切分！）
        val cutAt6 = OcrTextFormatter.isSafeStageBreak(stagedLines[5], stagedLines[6], stagedLines)
        val cutAt7 = OcrTextFormatter.isSafeStageBreak(stagedLines[6], stagedLines[7], stagedLines)
        val newStage19Ok = !cutAt6 && cutAt7
        if (newStage19Ok) newPassed++
        report.appendLine("[#19][两段式流水线] 第6行句中顺延至第7行句末切分 => ${if (!oldStage19Ok && newStage19Ok) "IMPROVED (v0.3.6 FAIL -> v0.3.7 PASS)" else "CHECK"}")

        // 场景 20：超过 45 字完全无标点极端长串的均衡保底切分（不留 < 6 字孤儿尾巴）
        val megaNoPunct = "这是一个刻意构造的超过四十五个汉字完全没有任何标点符号的超级长句子用来验证系统不会在最后只剩下两三个字时强行切断"
        val lineIdxForMega = List(megaNoPunct.length) { idx -> idx / 20 }
        val newMegaClauses = ReadHighlightAligner.splitIntoClauseRanges(megaNoPunct, lineIdxForMega)
            .map { megaNoPunct.substring(it.first, it.last + 1) }
        val oldMegaClauses = LegacyV036Baseline.splitClauseRanges(megaNoPunct, lineIdxForMega)
            .map { megaNoPunct.substring(it.first, it.last + 1) }
        val newMegaOk = newMegaClauses.size >= 2 && newMegaClauses.all { it.length >= 6 } && newMegaClauses.joinToString("") == megaNoPunct
        val oldMegaOk = oldMegaClauses.size >= 2 && oldMegaClauses.all { it.length >= 6 } && oldMegaClauses.joinToString("") == megaNoPunct
        if (oldMegaOk) oldPassed++
        if (newMegaOk) newPassed++
        report.appendLine("[#20][极端长句兜底] 55字无标点长串均衡细分且无孤儿尾巴 => old=${oldMegaClauses.map { it.length }}($oldMegaOk), new=${newMegaClauses.map { it.length }}($newMegaOk)")

        val totalScenarios = scenarios.size + 2
        report.appendLine("=========================================================================")
        report.appendLine("SUMMARY: v0.3.6 = $oldPassed/$totalScenarios (${oldPassed * 100 / totalScenarios}%)  vs  v0.3.7 = $newPassed/$totalScenarios (${newPassed * 100 / totalScenarios}%)")
        println(report.toString())

        assertTrue("Expected v0.3.7 to pass all $totalScenarios scenarios, got $newPassed/$totalScenarios\n$report", newPassed == totalScenarios)
        assertTrue("Expected v0.3.7 ($newPassed) to significantly outperform v0.3.6 ($oldPassed)", newPassed > oldPassed + 8)
    }

    private fun buildAllScenarios(): List<Scenario> {
        // 标准手机正文参数：字高 34px，行中心步进 Pitch = 54px（间隙 20px），正文列 40..980（宽 940px，约 20 汉字/行）
        return listOf(
            // ==================== 一、跨行句合并与防劈词 ====================
            Scenario(
                id = 1,
                category = "跨行句合并",
                name = "满行+2字短尾行（尾行OCR框高收缩25%，如“看”+“起来。”）",
                lines = listOf(
                    OcrTextFormatter.Line("前面还有一段正常满行的背景文字用来建立", 100..134, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("本页正文的基准行距和基准字高参考信息。", 154..188, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("但是实际截屏的时候这句话第一行排满看", 224..258, 40..976, inkDensity = 0.20f),
                    // 极短尾行中心 Y=295（Pitch=54 完全一致！），但 DBNet 框高收缩至 26px（34/26=1.31 >= 旧版 1.22！）
                    OcrTextFormatter.Line("起来。", 282..308, 40..155, inkDensity = 0.19f),
                ),
                expectedText = "前面还有一段正常满行的背景文字用来建立本页正文的基准行距和基准字高参考信息。\n但是实际截屏的时候这句话第一行排满看起来。",
                expectedClauses = listOf(
                    "前面还有一段正常满行的背景文字用来建立本页正文的基准行距和基准字高参考信息。",
                    "但是实际截屏的时候这句话第一行排满看起来。",
                ),
            ),
            Scenario(
                id = 2,
                category = "跨行句合并",
                name = "27字无逗号跨2行句（第1行23字+第2行4字，高亮绝不劈开）",
                lines = listOf(
                    OcrTextFormatter.Line("这句话中间没有任何逗号但是第一行已经排满到右边了", 100..134, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("看起来稳。", 154..186, 40..240, inkDensity = 0.20f),
                ),
                expectedText = "这句话中间没有任何逗号但是第一行已经排满到右边了看起来稳。",
                expectedClauses = listOf("这句话中间没有任何逗号但是第一行已经排满到右边了看起来稳。"),
            ),
            Scenario(
                id = 3,
                category = "跨行句合并",
                name = "跨3整行长段落（含句中逗号、句号与跨行衔接词）",
                lines = listOf(
                    OcrTextFormatter.Line("在手机上阅读长文章的时候，很多句子会自", 100..134, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("然地折成两行甚至三行来显示，这时候需要", 154..188, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("把每一段流畅连起来读完才不会出戏。", 208..242, 40..840, inkDensity = 0.20f),
                ),
                expectedText = "在手机上阅读长文章的时候，很多句子会自然地折成两行甚至三行来显示，这时候需要把每一段流畅连起来读完才不会出戏。",
                expectedClauses = listOf(
                    "在手机上阅读长文章的时候，",
                    "很多句子会自然地折成两行甚至三行来显示，",
                    "这时候需要把每一段流畅连起来读完才不会出戏。",
                ),
            ),
            Scenario(
                id = 4,
                category = "跨行句合并",
                name = "行尾遇长英文词提前折行（右端空5字宽但放不下长英文词）",
                lines = listOf(
                    OcrTextFormatter.Line("这是一行正常排满的基准正文用来确定右边界。", 100..134, 40..980, inkDensity = 0.20f),
                    // 右边空出 220px（约 6 个汉字宽），但下一行首词 ConfigurationManager 需要 ~380px，物理放不下！
                    OcrTextFormatter.Line("接下来请打开系统设置里的", 170..204, 40..760, inkDensity = 0.20f),
                    OcrTextFormatter.Line("ConfigurationManager 查看详情。", 224..258, 40..860, inkDensity = 0.20f),
                ),
                expectedText = "这是一行正常排满的基准正文用来确定右边界。\n接下来请打开系统设置里的ConfigurationManager 查看详情。",
                expectedClauses = listOf(
                    "这是一行正常排满的基准正文用来确定右边界。",
                    "接下来请打开系统设置里的ConfigurationManager 查看详情。",
                ),
            ),

            // ==================== 二、标题与正文分离 ====================
            Scenario(
                id = 5,
                category = "标题与正文分离",
                name = "大字号主标题 + 普通正文首句",
                lines = listOf(
                    OcrTextFormatter.Line("人工智能离线朗读排版升级", 40..90, 40..760, inkDensity = 0.30f),
                    OcrTextFormatter.Line("新版排版引擎参考了业界最成熟的段落聚类", 112..146, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("思路，能够精准识别标题与正文。", 166..200, 40..720, inkDensity = 0.20f),
                ),
                expectedText = "人工智能离线朗读排版升级\n新版排版引擎参考了业界最成熟的段落聚类思路，能够精准识别标题与正文。",
                expectedClauses = listOf(
                    "人工智能离线朗读排版升级",
                    "新版排版引擎参考了业界最成熟的段落聚类思路，",
                    "能够精准识别标题与正文。",
                ),
            ),
            Scenario(
                id = 6,
                category = "标题与正文分离",
                name = "同字号加粗二级小标题（占宽76%+间距微增18%）+ 正文首句",
                lines = listOf(
                    OcrTextFormatter.Line("前面先来一段正常正文建立本页的行距基线", 60..94, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("方便后面准确识别所有二级加粗小标题。", 114..148, 40..900, inkDensity = 0.20f),
                    // 同字号（34px），加粗（inkDensity=0.31），宽 76%，下方 Pitch=64（比 54 大 18%）
                    OcrTextFormatter.Line("为什么手机阅读最怕标题和正文粘连", 184..218, 40..760, inkDensity = 0.31f),
                    OcrTextFormatter.Line("当标题和下面第一句被拼成同一个高亮块时，", 248..282, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("语音会一口气把标题和正文混在一起读。", 302..336, 40..880, inkDensity = 0.20f),
                ),
                expectedText = "前面先来一段正常正文建立本页的行距基线方便后面准确识别所有二级加粗小标题。\n为什么手机阅读最怕标题和正文粘连\n当标题和下面第一句被拼成同一个高亮块时，语音会一口气把标题和正文混在一起读。",
                expectedClauses = listOf(
                    "前面先来一段正常正文建立本页的行距基线方便后面准确识别所有二级加粗小标题。",
                    "为什么手机阅读最怕标题和正文粘连",
                    "当标题和下面第一句被拼成同一个高亮块时，",
                    "语音会一口气把标题和正文混在一起读。",
                ),
            ),
            Scenario(
                id = 7,
                category = "标题与正文分离",
                name = "几乎满行的同字号加粗长标题（占宽90%+同间距）+ 正文首句",
                lines = listOf(
                    OcrTextFormatter.Line("正文基准行用来建立当前页面的标准字重和", 60..94, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("标准行中心步进。", 114..148, 40..360, inkDensity = 0.20f),
                    // 同字号、几乎满行（宽 90%）、下方间距也和正文几乎一致（Pitch=56），唯一强信号：加粗 + 无逗号短语！
                    OcrTextFormatter.Line("如何用纯端侧几何与字重模型彻底解决断句", 190..224, 40..890, inkDensity = 0.32f),
                    OcrTextFormatter.Line("下面开始正文第一句的详细技术原理解释，", 246..280, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("可以看到标题已经被干净独立出来了。", 300..334, 40..800, inkDensity = 0.20f),
                ),
                expectedText = "正文基准行用来建立当前页面的标准字重和标准行中心步进。\n如何用纯端侧几何与字重模型彻底解决断句\n下面开始正文第一句的详细技术原理解释，可以看到标题已经被干净独立出来了。",
            ),
            Scenario(
                id = 8,
                category = "标题与正文分离",
                name = "非加粗同字号中长小标题（15字占宽78%，右空4字）+ 正文首句",
                lines = listOf(
                    OcrTextFormatter.Line("正文第一段用来确立全屏的真实右边界和", 60..94, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("每行标准步进。", 114..148, 40..320, inkDensity = 0.20f),
                    // 不加粗、同字号、15 字占 78%（旧版 <72% 死角！），但右边仍空出 205px（> 5 字宽）
                    OcrTextFormatter.Line("第二部分核心功能使用注意事项", 190..224, 40..775, inkDensity = 0.20f),
                    OcrTextFormatter.Line("在日常使用过程中建议保持悬浮窗权限开启，", 246..280, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("轻点边缘即可开始朗读。", 300..334, 40..500, inkDensity = 0.20f),
                ),
                expectedText = "正文第一段用来确立全屏的真实右边界和每行标准步进。\n第二部分核心功能使用注意事项\n在日常使用过程中建议保持悬浮窗权限开启，轻点边缘即可开始朗读。",
            ),
            Scenario(
                id = 9,
                category = "标题与正文分离",
                name = "居中同字号短标题 + 左对齐正文首句",
                lines = listOf(
                    OcrTextFormatter.Line("总结与建议", 60..94, 400..620, inkDensity = 0.24f),
                    OcrTextFormatter.Line("以上就是本次安卓客户端排版引擎升级的全部", 116..150, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("核心改动与测试说明。", 170..204, 40..480, inkDensity = 0.20f),
                ),
                expectedText = "总结与建议\n以上就是本次安卓客户端排版引擎升级的全部核心改动与测试说明。",
            ),

            // ==================== 三、段落切分与版面结构 ====================
            Scenario(
                id = 10,
                category = "段落与结构",
                name = "现代网页/ChatGPT轻段距换段（段内Pitch=54，段间Pitch=70=+30%）",
                lines = listOf(
                    OcrTextFormatter.Line("第一段第一行排满屏幕所有可用宽度后自", 60..94, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("然折到第二行并在这里刚好排满写完句号。", 114..148, 40..975, inkDensity = 0.20f),
                    // 段间 Pitch=70（1.30x 标准步进），无缩进、上一行也刚好排满
                    OcrTextFormatter.Line("第二段紧接着开始讲述完全不同的新话题，", 184..218, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("并且同样自然折行到下一行结束。", 238..272, 40..720, inkDensity = 0.20f),
                ),
                expectedText = "第一段第一行排满屏幕所有可用宽度后自然折到第二行并在这里刚好排满写完句号。\n第二段紧接着开始讲述完全不同的新话题，并且同样自然折行到下一行结束。",
            ),
            Scenario(
                id = 11,
                category = "段落与结构",
                name = "电子书/小说传统中文首行空两格缩进换段（段距=行距）",
                lines = listOf(
                    OcrTextFormatter.Line("第一段开头空了两格然后一直写满这一行", 60..94, 110..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("接着顶格折行到第二行一直把这行也写满。", 114..148, 40..975, inkDensity = 0.20f),
                    // 间距完全等于行距（Pitch=54），但新段首行缩进 70px（约 2 字宽）
                    OcrTextFormatter.Line("第二段同样空了两格开始新的情节描写，", 168..202, 110..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("下面顶格继续衔接下去。", 222..256, 40..520, inkDensity = 0.20f),
                ),
                expectedText = "第一段开头空了两格然后一直写满这一行接着顶格折行到第二行一直把这行也写满。\n第二段同样空了两格开始新的情节描写，下面顶格继续衔接下去。",
            ),
            Scenario(
                id = 12,
                category = "段落与结构",
                name = "多条跨行列表项（1. / 2. / • 每条跨2行，项内合并、项间断开）",
                lines = listOf(
                    OcrTextFormatter.Line("1. 第一条建议的内容比较长需要自动折到", 60..94, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("第二行才能完整表达清楚。", 114..148, 76..600, inkDensity = 0.20f),
                    OcrTextFormatter.Line("2. 第二条建议同样跨越了两行用来测试列", 168..202, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("表项内部合并。", 222..256, 76..360, inkDensity = 0.20f),
                    OcrTextFormatter.Line("• 第三条无序列表独立成句。", 276..310, 40..620, inkDensity = 0.20f),
                ),
                expectedText = "1. 第一条建议的内容比较长需要自动折到第二行才能完整表达清楚。\n2. 第二条建议同样跨越了两行用来测试列表项内部合并。\n第三条无序列表独立成句。",
            ),
            Scenario(
                id = 13,
                category = "段落与结构",
                name = "用户原话场景：第一段正文 + 第二个小标题 + 第二段正文首句不粘连",
                lines = listOf(
                    OcrTextFormatter.Line("第一小节先介绍整体方案的背景和目标，", 60..94, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("这一段在屏幕里正常排满并结束。", 114..148, 40..720, inkDensity = 0.20f),
                    // 第二个标题（同字号略加粗或略留白，无标点）
                    OcrTextFormatter.Line("二、为什么不能只看固定阈值", 188..222, 40..640, inkDensity = 0.30f),
                    OcrTextFormatter.Line("因为不同软件的字号和行距差别很大，", 246..280, 40..900, inkDensity = 0.20f),
                    OcrTextFormatter.Line("所以需要动态统计每页的基准步进。", 300..334, 40..760, inkDensity = 0.20f),
                ),
                expectedText = "第一小节先介绍整体方案的背景和目标，这一段在屏幕里正常排满并结束。\n二、为什么不能只看固定阈值\n因为不同软件的字号和行距差别很大，所以需要动态统计每页的基准步进。",
                expectedClauses = listOf(
                    "第一小节先介绍整体方案的背景和目标，",
                    "这一段在屏幕里正常排满并结束。",
                    "二、为什么不能只看固定阈值",
                    "因为不同软件的字号和行距差别很大，",
                    "所以需要动态统计每页的基准步进。",
                ),
            ),

            // ==================== 四、特殊容器与窄排版 ====================
            Scenario(
                id = 14,
                category = "窄气泡与缩进块",
                name = "聊天气泡混合屏（宽AI回复 + 右侧窄用户气泡内跨2行句不误拆）",
                lines = listOf(
                    // 顶部 AI 回复（占满整屏 40..980）
                    OcrTextFormatter.Line("好的，我已经帮你把安卓版的语音速度切换", 60..94, 40..980, inkDensity = 0.20f),
                    OcrTextFormatter.Line("和防锁屏功能全部整理完毕了。", 114..148, 40..660, inkDensity = 0.20f),
                    // 右侧用户提问气泡（仅占 x=380..960，宽 580px < 全屏 72%！）
                    OcrTextFormatter.Line("那帮我看看如果一句话折成", 210..244, 380..960, inkDensity = 0.20f),
                    OcrTextFormatter.Line("两行能不能完整连读。", 264..298, 380..800, inkDensity = 0.20f),
                ),
                expectedText = "好的，我已经帮你把安卓版的语音速度切换和防锁屏功能全部整理完毕了。\n那帮我看看如果一句话折成两行能不能完整连读。",
                expectedClauses = listOf(
                    "好的，我已经帮你把安卓版的语音速度切换和防锁屏功能全部整理完毕了。",
                    "那帮我看看如果一句话折成两行能不能完整连读。",
                ),
            ),
            Scenario(
                id = 15,
                category = "窄气泡与缩进块",
                name = "左侧缩进引用卡片内跨3行长句（整体缩进且宽度仅68%）",
                lines = listOf(
                    OcrTextFormatter.Line("外层正文先占满整屏宽度用来建立参考。", 60..94, 40..980, inkDensity = 0.20f),
                    // 引用块：左侧缩进至 160，右侧 800（宽 640px < 全屏 72%）
                    OcrTextFormatter.Line("引用块里的文字整体缩进而且右", 160..194, 160..800, inkDensity = 0.20f),
                    OcrTextFormatter.Line("边也比外层正文更窄但依然是一", 214..248, 160..800, inkDensity = 0.20f),
                    OcrTextFormatter.Line("句完整的话。", 268..300, 160..400, inkDensity = 0.20f),
                ),
                expectedText = "外层正文先占满整屏宽度用来建立参考。\n引用块里的文字整体缩进而且右边也比外层正文更窄但依然是一句完整的话。",
            ),

            // ==================== 五、英文与中英混排 ====================
            Scenario(
                id = 16,
                category = "英文与中英混排",
                name = "英文短标题 + 英文3行折行段落（分离标题 + 词间补空格）",
                lines = listOf(
                    OcrTextFormatter.Line("Quick Start Guide", 60..92, 40..360, inkDensity = 0.30f),
                    OcrTextFormatter.Line("This screen reader automatically merges wrapped", 122..152, 40..960, inkDensity = 0.20f),
                    OcrTextFormatter.Line("English lines into natural sentences without", 170..200, 40..940, inkDensity = 0.20f),
                    OcrTextFormatter.Line("pausing awkwardly.", 218..248, 40..380, inkDensity = 0.20f),
                ),
                expectedText = "Quick Start Guide\nThis screen reader automatically merges wrapped English lines into natural sentences without pausing awkwardly.",
            ),
            Scenario(
                id = 17,
                category = "英文与中英混排",
                name = "英文缩写（Dr.）与版本号（v0.3.7）落在行尾不误断段",
                lines = listOf(
                    OcrTextFormatter.Line("According to the latest benchmark by Dr.", 60..90, 40..940, inkDensity = 0.20f),
                    OcrTextFormatter.Line("Smith on the Android release v0.3.7", 108..138, 40..910, inkDensity = 0.20f),
                    OcrTextFormatter.Line("the reading flow is much smoother.", 156..186, 40..800, inkDensity = 0.20f),
                ),
                expectedText = "According to the latest benchmark by Dr. Smith on the Android release v0.3.7 the reading flow is much smoother.",
            ),
            Scenario(
                id = 18,
                category = "英文与中英混排",
                name = "中英技术混排跨行 + AI引用角标过滤（[1]/¹²/。1）",
                lines = listOf(
                    OcrTextFormatter.Line("在 2026年 实测的 ChatGPT 与 Gemini[1,2]", 60..94, 40..975, inkDensity = 0.20f),
                    OcrTextFormatter.Line("混排页面中，跨行句子能够流畅连读。1", 114..148, 40..840, inkDensity = 0.20f),
                    OcrTextFormatter.Line("而且 iPhone 16 等正常数字不会被误删¹²。", 190..224, 40..880, inkDensity = 0.20f),
                ),
                expectedText = "在 2026年实测的 ChatGPT 与 Gemini混排页面中，跨行句子能够流畅连读。\n而且 iPhone 16 等正常数字不会被误删。",
            ),

            // ==================== 七、不朗读噪声过滤（链接 / Markdown / 装饰符号 / Emoji） ====================
            Scenario(
                id = 21,
                category = "链接与符号过滤",
                name = "行内裸网址链接过滤（https:// 与 www. 不念出来，正文不断句）",
                lines = listOf(
                    OcrTextFormatter.Line("详情请查看 https://github.com/liweimin/tts_tool/releases", 60..94, 40..960, inkDensity = 0.20f),
                    OcrTextFormatter.Line("或直接访问 www.example.com/docs 获取新版。", 114..148, 40..880, inkDensity = 0.20f),
                ),
                expectedText = "详情请查看或直接访问获取新版。",
            ),
            Scenario(
                id = 22,
                category = "链接与符号过滤",
                name = "整行纯网址 / 纯分隔线 / 表格框线自动跳过不读",
                lines = listOf(
                    OcrTextFormatter.Line("第一段正文正常朗读完毕。", 60..94, 40..560, inkDensity = 0.20f),
                    OcrTextFormatter.Line("------------------------", 114..134, 40..900, inkDensity = 0.15f),
                    OcrTextFormatter.Line("https://openai.com/index/gpt-4o/", 154..184, 40..720, inkDensity = 0.20f),
                    OcrTextFormatter.Line("|---|---|---|", 204..228, 40..500, inkDensity = 0.18f),
                    OcrTextFormatter.Line("第二段正文干净衔接。", 252..286, 40..480, inkDensity = 0.20f),
                ),
                expectedText = "第一段正文正常朗读完毕。\n第二段正文干净衔接。",
            ),
            Scenario(
                id = 23,
                category = "链接与符号过滤",
                name = "Markdown 符号 + Emoji + 箭头/复选框装饰图标剥离（不读实心圆点与图标名）",
                lines = listOf(
                    OcrTextFormatter.Line("### **核心升级亮点** 🔥", 40..84, 40..620, inkDensity = 0.30f),
                    OcrTextFormatter.Line("➜ 支持 `Edge-TTS` 极速抢跑 ✅", 108..142, 40..760, inkDensity = 0.20f),
                    OcrTextFormatter.Line("• 自动跳过无意义的装饰图标 ★☆", 162..196, 40..760, inkDensity = 0.20f),
                ),
                expectedText = "核心升级亮点\n支持 Edge-TTS 极速抢跑\n自动跳过无意义的装饰图标",
            ),
            Scenario(
                id = 24,
                category = "链接与符号过滤",
                name = "正常科技/数学/温度/货币符号保护（不误杀正文内容）",
                lines = listOf(
                    OcrTextFormatter.Line("当前版本 v0.3.7 提速 3.14 倍，支持 0.9x/1.2x/1.5x 与 100% 离线，室温 25℃，售价 ¥9.9。", 60..94, 40..980, inkDensity = 0.20f),
                ),
                expectedText = "当前版本 v0.3.7 提速 3.14 倍，支持 0.9x/1.2x/1.5x 与 100% 离线，室温 25℃，售价 ¥9.9。",
            ),
            Scenario(
                id = 25,
                category = "混合字号抗干扰",
                name = "顶部有小字弹窗/注脚干扰时，大字正文跨3行仍保持完整连读不误拆",
                lines = listOf(
                    // 模拟 Chrome 顶部小字弹窗（字高 20px，步进 26px）
                    OcrTextFormatter.Line("Translate page?", 120..142, 120..360, inkDensity = 0.20f),
                    OcrTextFormatter.Line("Chinese (Simplified) to", 148..168, 120..360, inkDensity = 0.20f),
                    OcrTextFormatter.Line("English", 174..194, 120..210, inkDensity = 0.20f),
                    // 正常大字号正文（字高 36px，步进 56px）跨 3 行完整一句话
                    OcrTextFormatter.Line("我们在手机上读长文章时如果一句话排", 320..356, 44..660, inkDensity = 0.20f),
                    OcrTextFormatter.Line("满第一行而且最后只剩两个字看起来很", 376..412, 44..660, inkDensity = 0.20f),
                    OcrTextFormatter.Line("顺畅。", 432..466, 44..150, inkDensity = 0.19f),
                ),
                expectedText = "Translate page? Chinese (Simplified) to English\n我们在手机上读长文章时如果一句话排满第一行而且最后只剩两个字看起来很顺畅。",
                expectedClauses = listOf(
                    "Translate page?",
                    "Chinese (Simplified) to English",
                    "我们在手机上读长文章时如果一句话排满第一行而且最后只剩两个字看起来很顺畅。",
                ),
            ),
        )
    }

    /**
     * 精确保留 v0.3.6-paddle 旧版拼行与 24 字高亮切分逻辑，用于客观 A/B 对比。
     */
    private object LegacyV036Baseline {
        private val cjkSpaceRegex = Regex(
            "([\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])\\s+(?=[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])",
        )
        private val listItemStart = Regex(
            """^(?:[•●▪◆◇■□▸▹►▶]\s*|[-*]\s+|\d{1,3}(?:[、．)）]|\.\s+|\.(?=[\u4e00-\u9fffA-Za-z]))|[（(][\d一二三四五六七八九十]+[)）]|[一二三四五六七八九十]+、|[①-⑳]|第[一二三四五六七八九十\d]+[、.：:，,])""",
        )
        private val unicodeSuperscriptRegex = Regex("[⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁽⁾]+")
        private val bracketCitationRegex = Regex("""(?:\[\s*\d{1,3}(?:\s*[,，\-–~]\s*\d{1,3})*\s*]|【\s*\d{1,3}(?:\s*[,，\-–~]\s*\d{1,3})*\s*】)""")
        private val inlineCircledCitationRegex = Regex("(?<=[^\\s])[①-⑳]+")
        private val postPunctCitationRegex = Regex(
            """(?<=[。！？…；”」』）】])(\s*\d{1,2})(?=$|\s|[\u4e00-\u9fff，,。！？；：”」』）])""",
        )

        private data class OldStats(
            val bodyLeft: Int,
            val bodyRight: Int,
            val minNormalGap: Int?,
        )

        fun joinScreenLinesWithBoxes(blocks: List<List<OcrTextFormatter.Line>>): OcrDocument {
            val lines = blocks.flatten()
            val stats = computeOldStats(lines)
            val sb = StringBuilder()
            val lineIds = mutableListOf<Int>()
            var prev: OcrTextFormatter.Line? = null
            var prevText = ""
            for ((idx, line) in lines.withIndex()) {
                val cleaned = clean(line.text)
                if (cleaned.isEmpty()) {
                    prev = null
                    prevText = ""
                    continue
                }
                if (sb.isNotEmpty()) {
                    if (prev == null || listItemStart.containsMatchIn(cleaned) ||
                        oldShouldStartNewParagraph(prev, prevText, line, cleaned, stats)
                    ) {
                        sb.append('\n')
                        lineIds.add(-1)
                    } else if (needsSpace(sb.last(), cleaned.first())) {
                        sb.append(' ')
                        lineIds.add(-1)
                    }
                }
                sb.append(cleaned)
                repeat(cleaned.length) { lineIds.add(idx) }
                prev = line
                prevText = cleaned
            }
            return OcrDocument(sb.toString(), List(sb.length) { null }, lineIds)
        }

        fun splitClauses(doc: OcrDocument): List<String> =
            splitClauseRanges(doc.text, doc.lineIndices).map { doc.text.substring(it.first, it.last + 1).trim() }

        fun splitClauseRanges(text: String, lineIndices: List<Int>): List<IntRange> {
            val baseRanges = ReadHighlightAligner.splitIntoClauseRanges(text, null)
            val result = mutableListOf<IntRange>()
            for (r in baseRanges) {
                val len = r.last - r.first + 1
                val sub = text.substring(r.first, r.last + 1)
                val isLatin = sub.count { it in 'a'..'z' || it in 'A'..'Z' } > len / 2
                val maxLen = if (isLatin) 54 else 24
                if (len <= maxLen) {
                    result.add(r)
                    continue
                }
                var cur = r.first
                while (cur <= r.last) {
                    val remaining = r.last - cur + 1
                    if (remaining <= maxLen) {
                        result.add(cur..r.last)
                        break
                    }
                    val target = cur + (maxLen * 0.72).toInt().coerceAtLeast(8)
                    val limit = minOf(r.last + 1, cur + maxLen)
                    var splitAt = -1
                    for (pos in target until limit) {
                        if (lineIndices.getOrElse(pos - 1) { -1 } != lineIndices.getOrElse(pos) { -1 }) {
                            splitAt = pos
                            break
                        }
                    }
                    if (splitAt < 0) splitAt = target
                    result.add(cur until splitAt)
                    cur = splitAt
                }
            }
            return result
        }

        private fun computeOldStats(lines: List<OcrTextFormatter.Line>): OldStats {
            val lefts = mutableListOf<Int>()
            val rights = mutableListOf<Int>()
            val gaps = mutableListOf<Int>()
            var prev: OcrTextFormatter.Line? = null
            for (line in lines) {
                val v = line.verticalBounds
                val prevV = prev?.verticalBounds
                if (v != null && prevV != null) {
                    val h = (v.last - v.first).coerceAtLeast(1)
                    val prevH = (prevV.last - prevV.first).coerceAtLeast(1)
                    val ratio = maxOf(h, prevH).toFloat() / minOf(h, prevH).toFloat()
                    val gap = v.first - prevV.last
                    if (gap > 0 && ratio < 1.22f) gaps.add(gap)
                }
                line.horizontalBounds?.let {
                    lefts.add(it.first)
                    rights.add(it.last)
                }
                prev = line
            }
            lefts.sort()
            rights.sort()
            gaps.sort()
            val bodyLeft = if (lefts.isEmpty()) 0 else lefts[(lefts.size * 0.25).toInt().coerceIn(0, lefts.lastIndex)]
            val bodyRight = if (rights.isEmpty()) 0 else rights[(rights.size * 0.85).toInt().coerceIn(0, rights.lastIndex)]
            val minGap = if (gaps.size >= 2) gaps[(gaps.size * 0.25).toInt().coerceIn(0, gaps.lastIndex)] else null
            return OldStats(bodyLeft, bodyRight, minGap)
        }

        private fun oldShouldStartNewParagraph(
            previous: OcrTextFormatter.Line,
            previousText: String,
            next: OcrTextFormatter.Line,
            nextText: String,
            stats: OldStats,
        ): Boolean {
            val previousY = previous.verticalBounds ?: return false
            val nextY = next.verticalBounds ?: return false
            val prevHeight = (previousY.last - previousY.first).coerceAtLeast(1)
            val nextHeight = (nextY.last - nextY.first).coerceAtLeast(1)
            val lineHeight = maxOf(prevHeight, nextHeight)
            val gap = nextY.first - previousY.last

            val heightRatio = maxOf(prevHeight, nextHeight).toFloat() / minOf(prevHeight, nextHeight).toFloat()
            if (heightRatio >= 1.22f) return true

            val previousX = previous.horizontalBounds
            val nextX = next.horizontalBounds
            if (previousX == null || nextX == null) return nextY.first <= previousY.first || gap >= lineHeight
            if (nextY.first + nextY.last <= previousY.first + previousY.last || gap >= 3 * lineHeight) return true
            if (previousX.last < nextX.first || nextX.last < previousX.first) return true

            val refLeft = stats.bodyLeft.takeIf { it > 0 } ?: minOf(previousX.first, nextX.first)
            val refRight = maxOf(stats.bodyRight, nextX.last, previousX.last)
            val refWidth = (refRight - refLeft).coerceAtLeast(1)
            val prevWidth = (previousX.last - previousX.first).coerceAtLeast(1)

            val nextIndent = nextX.first - refLeft
            val prevIndent = previousX.first - refLeft
            if (nextIndent >= nextHeight * 1.35f && prevIndent < nextHeight * 0.8f) return true

            val trailingSpace = refRight - previousX.last
            val firstTokenW = oldFirstTokenWidth(nextText, nextHeight.toFloat())
            val clearlyShortLine = prevWidth < refWidth * 0.72f &&
                trailingSpace > maxOf(nextHeight * 3.5f, firstTokenW + nextHeight * 1.5f)
            if (clearlyShortLine) return true

            val minGap = stats.minNormalGap
            if (minGap != null && minGap > 0 && gap >= minGap * 1.65f && gap >= lineHeight * 1.1f) return true

            if (gap < lineHeight || !OcrTextFormatter.endsWithRealSentencePunct(previousText)) return false
            return gap >= 2 * lineHeight || nextX.first - previousX.first > lineHeight / 2 ||
                nextX.last - previousX.last > 2 * lineHeight
        }

        private fun oldFirstTokenWidth(nextText: String, charHeight: Float): Float {
            val trimmed = nextText.trimStart()
            if (trimmed.isEmpty()) return charHeight
            val first = trimmed[0]
            if (first.isCjk() || first in '（'..'】') return charHeight * 1.15f
            var len = 0
            while (len < trimmed.length && !trimmed[len].isWhitespace() && !trimmed[len].isCjk()) len++
            return (len.coerceAtLeast(1) * charHeight * 0.62f).coerceAtMost(charHeight * 5.5f)
        }

        private fun clean(raw: String): String {
            var r = unicodeSuperscriptRegex.replace(raw.trim(), "")
            r = bracketCitationRegex.replace(r, "")
            r = inlineCircledCitationRegex.replace(r, "")
            r = postPunctCitationRegex.replace(r, "")
            return cjkSpaceRegex.replace(r.trim(), "$1")
        }

        private fun needsSpace(left: Char, right: Char): Boolean =
            !left.isCjk() && !right.isCjk() && left !in "([{“‘-" && right !in ",.;:!?%)]}”’"

        private fun Char.isCjk(): Boolean = this in '\u3400'..'\u9fff' ||
            this in '\uf900'..'\ufaff' || this in '\u3000'..'\u303f' || this in '\uff01'..'\uff60'
    }
}
