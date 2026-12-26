package com.stuassistant.app.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Test

class ItemsQuickParserTest {
    private val today = "2026-11-17"
    private val focus = "2026-11-25"

    private fun parse(text: String) = ItemsQuickParser.parse(text, today, focus)

    @Test fun spokenChineseHoursNeedContextAndAcceptRanges() {
        assertEquals(ItemsQuickParseResult("去图书馆", "2026-11-30", 840, 900, false),
            parse("下周一下午两点去图书馆"))
        assertEquals(ItemsQuickParseResult("讨论", focus, 870, 960, false),
            parse("下午两点半到四点讨论"))
        assertEquals(ItemsQuickParseResult("晨读", "2026-11-18", 540, 600, false),
            parse("明早九点晨读"))
        for (title in listOf("整理三点建议", "一点点进步", "第二点需要修改")) {
            assertEquals(ItemsQuickParseResult(title, null, null, null, false), parse(title))
        }
    }

    @Test fun calendarExampleUsesTomorrowEvenWhenAnotherWeekIsFocused() {
        val expected = ItemsQuickParseResult("开组会", "2026-11-18", 15 * 60, 16 * 60, false)
        assertEquals(expected, parse("明天下午 3 点开组会"))
        assertEquals(expected, parse("明天　下午　3　点　开组会"))
    }

    @Test fun halfPastAndExplicitMinutesRespectDurationAndFocusDate() {
        val expected = ItemsQuickParseResult("复习", focus, 15 * 60 + 30, 16 * 60, false)
        assertEquals(expected, parse("下午3点半复习半小时"))
        assertEquals(expected, parse("下午 3 点 30 分 复习 半小时"))
        assertEquals(expected, parse("下午 3 ： 30 复习 半小时"))
        assertEquals(expected, parse("15点30 复习 半小时"))
    }

    @Test fun rangeInheritsPeriodUnlessTheEndSuppliesItsOwn() {
        val expected = ItemsQuickParseResult("读书会", focus, 14 * 60 + 30, 16 * 60 + 15, false)
        assertEquals(expected, parse("下午 2 点半 到 4 点 15 分 读书会"))
        assertEquals(expected, parse("读书会 14:30 ～ 16：15"))
        assertEquals(
            ItemsQuickParseResult("答辩", focus, 11 * 60, 13 * 60 + 30, false),
            parse("上午11点至下午1点半答辩"),
        )
    }

    @Test fun malformedTimesDoNotConsumeTheTitleOrSchedulePartOfARange() {
        for (text in listOf(
            "25:90 复习", "125:30 复习", "14: 复习", "14:5 复习", "10:300 复习",
            "下午3点75分 复习", "14:00 到 16:70 复习", "24:00-18:00 复习",
            "下午4点到3点 复习", "25:00 复习半小时",
        )) {
            assertEquals(text, ItemsQuickParseResult(text, null, null, null, false), parse(text))
        }
        assertEquals(
            ItemsQuickParseResult("15:60 开会", "2026-11-18", null, null, true),
            parse("明天 15:60 开会"),
        )
    }

    @Test fun roomNumbersAndNonTimeTitleTextSurvive() {
        assertEquals(
            ItemsQuickParseResult("302 教室复习第3点", focus, 15 * 60, 16 * 60, false),
            parse("下午3点 302 教室复习第3点"),
        )
        for (title in listOf("整理第3点建议", "读书2小时", "练习1.5点透视")) {
            assertEquals(ItemsQuickParseResult(title, null, null, null, false), parse(title))
        }
    }

    @Test fun explicitEveningAndLateStartsKeepGridRoundingAndBounds() {
        assertEquals(
            ItemsQuickParseResult("讨论", today, 20 * 60 + 15, 21 * 60 + 15, false),
            parse("今晚8点10分讨论"),
        )
        assertEquals(
            ItemsQuickParseResult("讨论", focus, 21 * 60 + 30, 22 * 60, false),
            parse("晚上 10 点半讨论"),
        )
    }
}
