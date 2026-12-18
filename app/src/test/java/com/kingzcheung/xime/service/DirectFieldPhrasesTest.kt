package com.kingzcheung.xime.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectFieldPhrasesTest {
    private val phone = EditorFieldPolicy(EditorFieldPolicy.Kind.PHONE)
    private val number = EditorFieldPolicy(EditorFieldPolicy.Kind.NUMBER)
    private val email = EditorFieldPolicy(EditorFieldPolicy.Kind.ADDRESS)
    private val words = listOf("13800138000", "138-0013-8000", "+81 90 1234 5678", "我的手机", "me@example.com")

    @Test
    fun onlyPhoneNumberAndAddressFieldsOfferPhrases() {
        assertTrue(DirectFieldPhrases.offersIn(EditorFieldPolicy.Kind.PHONE))
        assertTrue(DirectFieldPhrases.offersIn(EditorFieldPolicy.Kind.NUMBER))
        assertTrue(DirectFieldPhrases.offersIn(EditorFieldPolicy.Kind.ADDRESS))
        listOf(EditorFieldPolicy.Kind.NUMBER_PASSWORD, EditorFieldPolicy.Kind.PASSWORD, EditorFieldPolicy.Kind.VISIBLE_PASSWORD,
            EditorFieldPolicy.Kind.DATE, EditorFieldPolicy.Kind.TIME, EditorFieldPolicy.Kind.DATETIME, EditorFieldPolicy.Kind.TEXT,
            EditorFieldPolicy.Kind.SEARCH_OR_ADDRESS).forEach { assertFalse(it.name, DirectFieldPhrases.offersIn(it)) }
    }

    @Test
    fun onlyPhrasesTheFieldAccepts() {
        // 手机号框：数字、+ - 空格都收；中文、邮箱不给。
        assertEquals(listOf("13800138000", "138-0013-8000", "+81 90 1234 5678"),
            DirectFieldPhrases.accepted(words, phone::typedLiteral))
        // 数字框只收数字（不带正负号时 + - 也不收）。
        assertEquals(listOf("13800138000"), DirectFieldPhrases.accepted(words, number::typedLiteral))
        // 邮箱框收 ASCII，不给中文。
        assertEquals(listOf("13800138000", "138-0013-8000", "+81 90 1234 5678", "me@example.com"),
            DirectFieldPhrases.accepted(words, email::typedLiteral))
        // 全角数字的短语按半角收。
        assertEquals(listOf("１３８"), DirectFieldPhrases.accepted(listOf("１３８"), phone::typedLiteral))
    }

    @Test
    fun multiCharKeyIsTextOnlyWhenItIsACell() {
        val cells = listOf("+", "-", "13800138000", "1", "2")
        assertTrue(DirectFieldPhrases.isCellText("13800138000", cells))
        assertFalse(DirectFieldPhrases.isCellText("+", cells))
        assertFalse(DirectFieldPhrases.isCellText("delete", cells))
        assertFalse(DirectFieldPhrases.isCellText("clear_all", cells))
    }
}
