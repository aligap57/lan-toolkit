package com.aligap.lantoolkit

import com.aligap.lantoolkit.data.serverKeyOf
import com.aligap.lantoolkit.net.ConnSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SavedDevicesTest {
    @Test fun dedupKey() {
        val a = ConnSpec("SMB", "192.168.1.101", 0, "share", "ali", "p1")
        val b = ConnSpec("smb", "192.168.1.101/", share = "other", user = "ali", pass = "p2")
        assertEquals(serverKeyOf(a), serverKeyOf(b))                       // same proto/host/user -> one entry
        assertNotEquals(serverKeyOf(a), serverKeyOf(a.copy(user = "bob")))
        assertEquals(serverKeyOf(ConnSpec("FTP", "h", 0, user = "u")), serverKeyOf(ConnSpec("FTP", "h", 21, user = "u")))
        assertNotEquals(serverKeyOf(ConnSpec("FTP", "h", 2121, user = "u")), serverKeyOf(ConnSpec("FTP", "h", 21, user = "u")))
    }
}
