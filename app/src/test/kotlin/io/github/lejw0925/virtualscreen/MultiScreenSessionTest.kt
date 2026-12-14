package io.github.lejw0925.virtualscreen

import android.app.Application
import android.content.Context
import io.github.lejw0925.virtualscreen.backend.BackendKind
import io.github.lejw0925.virtualscreen.core.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk=[34],application=Application::class)
class MultiScreenSessionTest {
    private val context: Context get()=RuntimeEnvironment.getApplication()

    private fun manager(): Pair<VirtualScreenSessionManager, MutableList<FakeBackend>> {
        val extras=mutableListOf<FakeBackend>()
        val manager=VirtualScreenSessionManager(context, FakeBackend(BackendKind.ROOT), FakeBackend(BackendKind.SHIZUKU),
            backendFactory={ kind -> FakeBackend(kind).also(extras::add) })
        return manager to extras
    }

    @Test fun multipleScreensKeepIndependentObservationsAndCloseOneAtATime() = runBlocking {
        val (manager, extras)=manager()
        val lease=(manager.acquireLease("agent") as LeaseDecision.Granted).lease
        val first=manager.create(lease.owner,lease.token)
        val second=manager.create(lease.owner,lease.token)
        assertTrue(first.ok); assertTrue(second.ok)
        val a=first.values.getValue("screen_id") as String
        val b=second.values.getValue("screen_id") as String
        assertNotEquals(a,b)
        assertEquals(2,manager.state.value.screens.size)
        assertEquals(2,manager.summaries().size)
        assertTrue(manager.observe(lease.owner,lease.token,screenId=a).isSuccess)
        assertTrue(manager.observe(lease.owner,lease.token,screenId=b).isSuccess)
        assertTrue(manager.close(lease.owner,lease.token,a).ok)
        assertEquals(1,manager.state.value.screens.size)
        assertEquals(b,manager.state.value.sessionId)
        assertTrue(manager.observe(lease.owner,lease.token,screenId=b).isSuccess)
        assertTrue(manager.closeAll(lease.owner,lease.token).ok)
        assertEquals(0,manager.state.value.screens.size)
        assertNull(manager.state.value.displayId)
        manager.shutdown()
    }

    @Test fun selectScreenChangesTheDefaultTargetWithoutReconfiguring() = runBlocking {
        val (manager, _)=manager()
        val lease=(manager.acquireLease("agent") as LeaseDecision.Granted).lease
        val a=manager.create(lease.owner,lease.token).values.getValue("screen_id") as String
        val b=manager.create(lease.owner,lease.token).values.getValue("screen_id") as String
        assertEquals(b,manager.state.value.sessionId)
        assertTrue(manager.selectScreen(a).ok)
        assertEquals(a,manager.state.value.sessionId)
        assertEquals(a,manager.state.value.activeScreenId)
        assertEquals(2,manager.state.value.screens.size)
        manager.shutdown()
    }

    @Test fun screenLimitCanBeRaisedByRuntimePolicyButStaysBounded() = runBlocking {
        val previous=RuntimePolicies.maxScreens
        try {
            RuntimePolicies.set("max_screens", 2)
            val (manager, _)=manager()
            val lease=(manager.acquireLease("agent") as LeaseDecision.Granted).lease
            assertTrue(manager.create(lease.owner,lease.token).ok)
            assertTrue(manager.create(lease.owner,lease.token).ok)
            assertEquals("SCREEN_LIMIT_REACHED",manager.create(lease.owner,lease.token).code)
            RuntimePolicies.set("max_screens", 8)
            assertEquals(8,RuntimePolicies.maxScreens)
            manager.shutdown()
        } finally { RuntimePolicies.set("max_screens", previous.toLong()) }
    }

    @Test fun hotfixCanRegisterAToolAndRollBack() {
        val hotfix=HotfixManager(context)
        hotfix.initialize()
        assertTrue(hotfix.status.value.error, hotfix.status.value.available)
        val script="""
            avs.setPolicy('max_screens', 6);
            avs.registerTool('echo_args', 'Echo a value', JSON.stringify({
              type: 'object',
              properties: { purpose: { type: 'string' }, value: { type: 'string' } },
              required: ['purpose'],
              additionalProperties: false
            }), function (argsJson) {
              var args = JSON.parse(argsJson);
              return JSON.stringify({ ok: true, values: { echo: args.value } });
            });
        """.trimIndent()
        val applied=hotfix.apply(script,"test-hotfix","Echo tool",false)
        assertTrue(applied.exceptionOrNull()?.message,applied.isSuccess)
        assertTrue(hotfix.tools().any { it.name=="echo_args" })
        val result=hotfix.callCustom("echo_args",JSONObject().put("purpose","Test hotfix tool").put("value","hello"))
        assertNotNull(result)
        val envelope=requireNotNull(result)
        assertTrue(envelope.ok)
        assertEquals("hello",envelope.values["echo"])
        assertEquals(6,RuntimePolicies.maxScreens)
        assertTrue(hotfix.rollback().isSuccess)
        assertTrue(hotfix.tools().isEmpty())
        hotfix.disable()
        RuntimePolicies.set("max_screens", VirtualScreenSessionManager.DEFAULT_MAX_SCREENS.toLong())
    }
}
