package app.univpn.platform.linux

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals

class AddressesTest {
    @Test
    fun `addresses have their usual short form`() {
        for (text in listOf("192.0.2.1", "::", "::1", "fd00::", "fd00::1", "fd99:1::1:0:0:1", "2001:db8:1:2:3:4:5:6", "2001:db8:0:1:1:1:1:1", "10.0.0.0")) {
            assertEquals(text, Addresses.text(InetAddress.getByName(text)))
        }
    }
}
