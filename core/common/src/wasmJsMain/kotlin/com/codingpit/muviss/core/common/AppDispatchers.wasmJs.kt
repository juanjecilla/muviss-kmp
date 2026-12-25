package com.codingpit.muviss.core.common

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

actual fun platformIoDispatcher(): CoroutineDispatcher = Dispatchers.Default

/** JavaScript has one thread, so a transaction body is already confined to it. */
actual fun newTransactionThreadDispatcher(): CoroutineDispatcher = Dispatchers.Default
