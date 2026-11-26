package com.upcpocket.app.campus

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class CampusNetworkPolicyTest {
    @Test fun vpnOwnerNeverSkipsSchoolTlsAndOnlyIdentifiedSchoolVpnMayUsePublicAddresses() = kotlinx.coroutines.runBlocking {
        for (known in listOf(true, false)) {
            var calls = 0
            assertEquals(CampusNetwork.Access.UNAVAILABLE, CampusNetwork.verifiedVpnAccess(known) { privateOnly ->
                calls++
                assertEquals(!known, privateOnly)
                false
            })
            assertEquals(1, calls)
            assertEquals(if (known) CampusNetwork.Access.SCHOOL_VPN else CampusNetwork.Access.PRIVATE_CAMPUS_ROUTE,
                CampusNetwork.verifiedVpnAccess(known) { true })
        }
    }
    @Test fun campusSsidUsesTheRequestedCaseSensitivePrefix() {
        for (name in listOf("UPC", "\"UPC-Mobile\"", "UPC-ChinaUnicom")) assertTrue(CampusNetwork.isCampusSsid(name))
        for (name in listOf(null, "", "<unknown ssid>", "Home-UPC", "upc")) assertFalse(CampusNetwork.isCampusSsid(name))
    }

    @Test fun privateCampusProbeExcludesLoopbackLinkLocalAndPublicAddresses() {
        for (address in listOf("10.1.1.9", "172.30.1.2", "192.168.1.9", "fd44::1"))
            assertTrue(CampusNetwork.privateAddress(InetAddress.getByName(address)))
        for (address in listOf("127.0.0.1", "169.254.2.3", "11.0.0.1", "fe80::1", "2001:db8::1", "::1"))
            assertFalse(CampusNetwork.privateAddress(InetAddress.getByName(address)))
    }

    @Test fun localTimetableTodoAndFocusStayOpenWhileCampusDestinationsAreProtected() {
        for (route in listOf("timetable.week", "todo.list", "focus", null)) assertFalse(requiresCampusRoute(route))
        for (route in listOf("library.home", "classroom.free", "shiguang.home", "serviceportal.home", "power.tangdaowan", "card.history"))
            assertTrue(requiresCampusRoute(route))
    }

    @Test fun miniProgramsUseVerifiedIdsAndOnlyTheirDirectoryNames() {
        assertEquals("gh_7ca6b1365b77", CampusMiniProgram.ID_CARD.originalId)
        assertEquals("gh_e0cc9df9a54e", CampusMiniProgram.KUXUETU.originalId)
        assertEquals("i石大", CampusMiniProgram.ID_CARD.directoryNames.first())
        assertArrayEquals(arrayOf("酷学途"), CampusMiniProgram.KUXUETU.directoryNames)
    }
}
