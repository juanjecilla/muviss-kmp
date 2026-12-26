package com.codingpit.muviss.core.common.update

/**
 * Whether this platform offers the "new version available" notice (#82, ADR 0041). Only the desktop
 * build does: its installers are downloaded by hand and never update. Android and iOS update through
 * their stores, and web is always the latest version. Where this is false nothing is shown and no
 * request is made, which is the whole privacy promise for the feature.
 */
expect val platformCanCheckForUpdates: Boolean
