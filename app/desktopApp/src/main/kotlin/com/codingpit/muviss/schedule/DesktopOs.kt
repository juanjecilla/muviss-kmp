package com.codingpit.muviss.schedule

enum class DesktopOs {
    MAC,
    WINDOWS,
    LINUX,
    ;

    companion object {
        fun of(osName: String): DesktopOs = when {
            osName.startsWith("Mac") -> MAC
            osName.startsWith("Windows") -> WINDOWS
            else -> LINUX
        }

        val current: DesktopOs get() = of(System.getProperty("os.name").orEmpty())
    }
}
