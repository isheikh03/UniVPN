package app.univpn.platform.windows

import app.univpn.platform.windows.TrafficBlock.Condition
import app.univpn.platform.windows.TrafficBlock.Field
import app.univpn.platform.windows.TrafficBlock.FilterKey
import app.univpn.platform.windows.TrafficBlock.Layer
import app.univpn.platform.windows.TrafficBlock.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrafficBlockTest {
    private val openings = Openings(listOf("192.0.2.7", "2001:db8::7"), listOf("10.5.0.0/16"), listOf("192.168.1.0/24", "172.20.0.0/20"), listOf("172.20.0.0/20"))
    private val plan = TrafficBlock.plan(openings)

    @Test
    fun `everything is blocked everywhere, and only blocking rules have no condition`() {
        for (layer in Layer.entries) assertEquals(emptyList(), plan[FilterKey(Rule.EVERYTHING, layer)], "$layer")
        assertTrue(plan.all { (key, conditions) -> conditions.isNotEmpty() || key.rule == Rule.EVERYTHING }, "Without a condition, a filter fits everything")
        assertEquals(listOf(Rule.NAMES, Rule.EVERYTHING), Rule.entries.filter { it.blocks })
        assertTrue(Rule.entries.all { it == Rule.EVERYTHING || it.weight > Rule.EVERYTHING.weight })
        val nothing = TrafficBlock.plan(Openings(emptyList(), emptyList(), emptyList(), emptyList()))
        assertTrue(nothing.all { (key, conditions) -> conditions.isNotEmpty() || key.rule == Rule.EVERYTHING })
    }

    @Test
    fun `each address is only asked for where addresses of its kind are`() {
        assertEquals(listOf<Condition>(Condition.Network(Field.REMOTE_ADDRESS, "192.0.2.7")), plan[FilterKey(Rule.SERVERS, Layer.CONNECT_V4)])
        assertEquals(listOf<Condition>(Condition.Network(Field.REMOTE_ADDRESS, "2001:db8::7")), plan[FilterKey(Rule.SERVERS, Layer.CONNECT_V6)])
        assertFalse(FilterKey(Rule.EXCLUDED, Layer.CONNECT_V6) in plan)
    }

    @Test
    fun `name lookups outside the VPN are blocked although the router is on the local network`() {
        assertTrue(Rule.NAMES.weight > Rule.LOCAL.weight && Rule.NAMES.weight > Rule.EXCLUDED.weight)
        assertTrue(Rule.NAMES.weight < Rule.TUNNEL.weight && Rule.NAMES.weight < Rule.LOOPBACK.weight)
        assertTrue(FilterKey(Rule.NAMES, Layer.CONNECT_V4) in plan && FilterKey(Rule.NAMES, Layer.CONNECT_V6) in plan)
    }

    @Test
    fun `virtual machines get their answers, but no way out`() {
        assertEquals(listOf<Condition>(Condition.Network(Field.DESTINATION, "172.20.0.0/20")), plan[FilterKey(Rule.LOCAL, Layer.FORWARD_V4)])
        assertFalse(FilterKey(Rule.SERVERS, Layer.FORWARD_V4) in plan)
    }

    @Test
    fun `the VPN passes only once its adapter is known`() {
        assertFalse(plan.keys.any { it.rule == Rule.TUNNEL })
        val open = TrafficBlock.plan(openings.copy(tunnel = 77))
        assertEquals(Layer.entries.toSet(), open.keys.filter { it.rule == Rule.TUNNEL }.map { it.layer }.toSet())
        assertEquals(plan, open.filterKeys { it.rule != Rule.TUNNEL })
    }

    @Test
    fun `every filter has a name of its own that never changes`() {
        val all = Rule.entries.flatMap { rule -> Layer.entries.map { FilterKey(rule, it).id } }
        assertEquals(all.size, all.toSet().size)
        assertEquals("7be10000-4a6d-4e0b-9d35-c1a7e2904f31", "${FilterKey(Rule.LOOPBACK, Layer.CONNECT_V4).id}")
        assertEquals("7be1003d-4a6d-4e0b-9d35-c1a7e2904f31", "${FilterKey(Rule.EVERYTHING, Layer.FORWARD_V6).id}")
    }
}
