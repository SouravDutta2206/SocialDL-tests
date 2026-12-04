package com.socialdl.src.core.python

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class PythonEngineGateTest {

    @Test
    fun `withExclusiveAccess waits for active exclusive work and serializes writers`() = runBlocking {
        val engine = PythonEngine(Dispatchers.Default)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val first = async {
            engine.withExclusiveAccess {
                events += "first-start"
                firstEntered.complete(Unit)
                releaseFirst.await()
                events += "first-end"
            }
        }

        firstEntered.await()

        val second = async {
            engine.withExclusiveAccess {
                events += "second-start"
                events += "second-end"
            }
        }

        delay(50)
        assertTrue("second writer must not enter before first releases", "second-start" !in events)
        releaseFirst.complete(Unit)

        first.await()
        second.await()

        assertTrue(events == listOf("first-start", "first-end", "second-start", "second-end"))
    }
}
