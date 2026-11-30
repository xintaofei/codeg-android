package app.codeg.android.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Waiting for you": what a connection is parked on, and how the lists come to know it. */
class AttentionRegistryTest {

    private val a = ConnectionIdentity.of("p1", "https://a", "tok")
    private val b = ConnectionIdentity.of("p2", "https://b", "tok")

    @Test
    fun `the hardest block wins, and an empty question set asks nothing`() {
        assertEquals(BlockingKind.PERMISSION, BlockingPrompts.kindOf(permission = true, questions = 2, planApproval = true))
        assertEquals(BlockingKind.QUESTION, BlockingPrompts.kindOf(permission = false, questions = 1, planApproval = true))
        assertEquals(BlockingKind.PLAN, BlockingPrompts.kindOf(permission = false, questions = null, planApproval = true))
        assertNull(BlockingPrompts.kindOf(permission = false, questions = 0, planApproval = false))
        assertNull(BlockingPrompts.kindOf(permission = false, questions = null, planApproval = false))
    }

    @Test
    fun `a card coming and going shows and clears the mark`() {
        val registry = AttentionRegistry()
        val owner = registry.newOwner()
        val key = AttentionRegistry.Key(a, 7)
        registry.publish(owner, key, BlockingKind.PERMISSION)
        assertEquals(mapOf(7 to BlockingKind.PERMISSION), AttentionRegistry.forIdentity(registry.entries.value, a))
        // The request resolved: the screen says "nothing" for the same conversation.
        registry.publish(owner, key, null)
        assertTrue(AttentionRegistry.forIdentity(registry.entries.value, a).isEmpty())
    }

    @Test
    fun `a screen that lets its connection go, or closes, takes its word back`() {
        val registry = AttentionRegistry()
        val owner = registry.newOwner()
        registry.publish(owner, AttentionRegistry.Key(a, 7), BlockingKind.QUESTION)
        // No connection held: no key.
        registry.publish(owner, null, BlockingKind.QUESTION)
        assertTrue(registry.entries.value.isEmpty())
        registry.publish(owner, AttentionRegistry.Key(a, 7), BlockingKind.QUESTION)
        registry.withdraw(owner)
        assertTrue(registry.entries.value.isEmpty())
    }

    @Test
    fun `the same id on another server is another conversation`() {
        val registry = AttentionRegistry()
        registry.publish(registry.newOwner(), AttentionRegistry.Key(a, 7), BlockingKind.PLAN)
        assertTrue(AttentionRegistry.forIdentity(registry.entries.value, b).isEmpty())
        assertTrue(AttentionRegistry.forIdentity(registry.entries.value, null).isEmpty())
        // A token edit is another identity too.
        assertTrue(AttentionRegistry.forIdentity(registry.entries.value, ConnectionIdentity.of("p1", "https://a", "other")).isEmpty())
    }

    @Test
    fun `two screens on one conversation don't erase each other`() {
        val registry = AttentionRegistry()
        val first = registry.newOwner()
        val second = registry.newOwner()
        val key = AttentionRegistry.Key(a, 7)
        registry.publish(first, key, BlockingKind.PLAN)
        registry.publish(second, key, BlockingKind.PERMISSION)
        assertEquals(BlockingKind.PERMISSION, AttentionRegistry.forIdentity(registry.entries.value, a)[7])
        registry.withdraw(second)
        assertEquals(BlockingKind.PLAN, AttentionRegistry.forIdentity(registry.entries.value, a)[7])
    }

    @Test
    fun `saying the same again changes nothing`() {
        val key = AttentionRegistry.Key(a, 7)
        val once = AttentionRegistry.reduce(emptyMap(), 1, key, BlockingKind.PLAN)
        assertSame(once, AttentionRegistry.reduce(once, 1, key, BlockingKind.PLAN))
    }
}
