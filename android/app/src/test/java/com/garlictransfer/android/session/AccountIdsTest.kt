package com.garlictransfer.android.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AccountIdsTest {
    @Test
    fun decimalIdsStayAsTheyAre() {
        assertEquals("1234567890123456789", AccountIds.decimal(" 1234567890123456789 "))
        assertEquals("18446744073709551615", AccountIds.decimal("18446744073709551615"))
    }

    @Test
    fun hexIdsFromTheDesktopAppBecomeDecimal() {
        assertEquals("11651590505119483672", AccountIds.decimal("a1b2c3d4e5f60718"))
        assertEquals("11651590505119483672", AccountIds.decimal("A1B2-C3D4-E5F6-0718"))
        assertEquals("255", AccountIds.decimal("0xff"))
    }

    @Test
    fun canonicalAccountSupportsLittleEndianBase64AndUnsignedValues() {
        val id = AccountIds.Account("4822678189205111", "0011223344556677")
        assertEquals(id, AccountIds.parse("4822678189205111"))
        assertEquals(id, AccountIds.parse("0x0011223344556677"))
        assertEquals(id, AccountIds.parse(" d2ZVRDMiEQA= "))
        assertEquals("18446744073709551615", AccountIds.decimal("//////////8="))
        assertEquals("9223372036854775808", AccountIds.decimal("AAAAAAAAAIA="))
        assertEquals("18374403900871474942", AccountIds.decimal("/v7+/v7+/v4="))
        assertEquals("4307", AccountIds.decimal("0xAAAAAAAAA="))
    }

    @Test
    fun numericInputIsDecimalAndExistingSixteenDigitHexRemainsHex() {
        assertEquals("1234567890123456", AccountIds.decimal("1234567890123456"))
        val saved = AccountIds.restore("1234567890123456")
        assertEquals("0x1234567890123456", saved)
        assertEquals("1311768467284833366", AccountIds.decimal(saved))
        assertEquals(saved, AccountIds.restore(saved))
        assertEquals("d2ZVRDMiEQA=", AccountIds.restore("d2ZVRDMiEQA="))
    }

    @Test
    fun anythingElseIsRefused() {
        for (bad in listOf("", "-1", "AAAAAAAAAAA=", "d2ZVRDMiEQB=", "d2ZVRDMiEQA==",
            "AQIDBA==", "0011-22", "0x10000000000000000", "123456789012345678901234567890")) {
            assertNull(AccountIds.parse(bad))
        }
        assertNull(AccountIds.decimal("0"))
        assertNull(AccountIds.decimal("18446744073709551616"))
        assertNull(AccountIds.decimal("12ab"))
        assertNull(AccountIds.decimal("0x"))
        assertNull(AccountIds.decimal("g1b2c3d4e5f60718"))
    }
}
