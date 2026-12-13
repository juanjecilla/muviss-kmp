package com.codingpit.muviss.core.common.notifications

/**
 * Whether this platform offers Muviss to an on-device assistant through AppFunctions (#1459): Android does, the other
 * targets have no such surface. Settings shows the assistant switch only where it applies.
 */
expect val platformHasAppFunctions: Boolean
