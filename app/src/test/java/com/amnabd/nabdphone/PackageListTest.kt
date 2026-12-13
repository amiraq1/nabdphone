package com.amnabd.nabdphone

import org.junit.Assert.*
import org.junit.Test

class PackageListTest {
    @Test fun parsesAndDeduplicates() {
        assertEquals(listOf("com.one.app", "org.two.app"), PackageList.parse(" com.one.app,org.two.app\r\ncom.one.app "))
    }
    @Test fun rejectsInvalidValues() {
        assertEquals(listOf("invalid", "com.example.*", "com..bad"), PackageList.invalid(listOf("invalid", "com.example.*", "com..bad", "com.example.valid")))
    }
}
