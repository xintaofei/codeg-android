package app.codeg.android.feature.tasks

import app.codeg.android.core.common.DeepLinkRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `codeg://task/<id>` (appendix E §E.3.2). */
class TaskDeepLinkTest {

    @Test
    fun `deep link codeg task id opens the to-do`() {
        assertEquals(DeepLinkRoute.OpenTask(12), DeepLinkRoute.parse("codeg://task/12"))
        assertEquals(DeepLinkRoute.OpenTask(12), DeepLinkRoute.parse("CODEG://Task/12/"))
        assertNull(DeepLinkRoute.parse("codeg://task/abc"))
        assertNull(DeepLinkRoute.parse("codeg://task/0"))
        assertNull(DeepLinkRoute.parse("codeg://task"))
        assertNull(DeepLinkRoute.parse("https://task/12"))
        assertTrue(DeepLinkRoute.parse("codeg://conversation/12") is DeepLinkRoute.OpenConversation)
    }
}
