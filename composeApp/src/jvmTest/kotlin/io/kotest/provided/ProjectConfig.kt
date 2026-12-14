package io.kotest.provided

import io.kotest.core.config.AbstractProjectConfig
import io.kotest.engine.concurrency.SpecExecutionMode
import io.kotest.engine.coroutines.ThreadPerSpecCoroutineContextFactory

object ProjectConfig : AbstractProjectConfig() {
    override val specExecutionMode = SpecExecutionMode.Concurrent

    // Concurrent specs otherwise share the one "Test worker" thread, so a spec that blocks it
    // (runBlocking, Thread.sleep) delays every other spec's coroutines; timing assertions and
    // `until` waits in those specs then fail.
    override val coroutineDispatcherFactory = ThreadPerSpecCoroutineContextFactory
}
