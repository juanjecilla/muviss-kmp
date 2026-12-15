package com.codingpit.muviss.core.common

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.Executors

actual fun platformIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

actual fun newTransactionThreadDispatcher(): CoroutineDispatcher = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "muviss-transactions").apply { isDaemon = true } }.asCoroutineDispatcher()
