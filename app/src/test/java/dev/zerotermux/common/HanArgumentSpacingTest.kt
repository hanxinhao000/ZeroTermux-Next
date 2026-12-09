package dev.zerotermux.common

import org.junit.Assert.assertEquals
import org.junit.Test

class HanArgumentSpacingTest {

    private fun format(template: String, vararg args: Any): String =
        joinHanArguments(String.format(template, *markArguments(args)))

    @Test
    fun `a Chinese name between Chinese words loses the spaces around it`() {
        assertEquals("卸载扩展按键编辑？", format("卸载 %1\$s？", "扩展按键编辑"))
        assertEquals("由运行时测试提供", format("由 %1\$s 提供", "运行时测试"))
    }

    @Test
    fun `a Latin name keeps the spaces Chinese puts next to Latin text`() {
        assertEquals("停止 Debian 13？", format("停止 %1\$s？", "Debian 13"))
        assertEquals("由 Runtime test 提供", format("由 %1\$s 提供", "Runtime test"))
    }

    @Test
    fun `each side of a mixed name follows its own neighbour`() {
        assertEquals("由 Termux 原生环境提供", format("由 %1\$s 提供", "Termux 原生环境"))
        assertEquals("打开原生 Termux 的终端", format("打开 %1\$s 的终端", "原生 Termux"))
    }

    @Test
    fun `numbers and English templates are left as they are`() {
        assertEquals("此环境中有 2 个终端会话", format("此环境中有 %1\$d 个终端会话", 2))
        assertEquals("Provided by 运行时测试", format("Provided by %1\$s", "运行时测试"))
    }

    @Test
    fun `no marker survives formatting`() {
        val text = format("将从 %1\$s 版更新到 %2\$s 版", "1.0", "2.0")
        assertEquals("将从 1.0 版更新到 2.0 版", text)
    }
}
