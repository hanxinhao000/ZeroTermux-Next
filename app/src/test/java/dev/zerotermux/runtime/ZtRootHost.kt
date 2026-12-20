package dev.zerotermux.runtime

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files

/**
 * `libztroot.so` built for the host with its C compiler (`-DZTROOT_HOST_TEST`, which lets
 * tests point the mount guard at a fixture table with `ZTROOT_MOUNTS_FILE`), so tests can
 * run the real subcommands against temporary directories. Built once per test JVM. Linux
 * and macOS hosts run these tests (the mount handling that needs Linux is compiled out on
 * macOS); elsewhere [program] skips the calling test.
 */
internal object ZtRootHost {

    data class Result(val exitCode: Int, val stdout: ByteArray, val stderr: String) {
        val text: String get() = stdout.toString(Charsets.UTF_8)
    }

    private val built: File? by lazy { build() }

    /** The built program, or skips the calling test when this host cannot build it. */
    fun program(): File {
        assumeTrue("the program is built and run on Linux or macOS with a C compiler", supported())
        return checkNotNull(built)
    }

    private fun supported(): Boolean =
        System.getProperty("os.name") in setOf("Linux", "Mac OS X") && File("/usr/bin/cc").canExecute()

    private fun build(): File? {
        if (!supported()) return null
        val sources = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "src/main/cpp/ztroot") }
            .first { it.isDirectory }
            .listFiles { file -> file.extension == "c" }!!
            .map { it.path }
            .sorted()
        val output = Files.createTempDirectory("ztroot-host").toFile().also { it.deleteOnExit() }
        val binary = File(output, "ztroot").also { it.deleteOnExit() }
        val compile = ProcessBuilder(
            listOf("/usr/bin/cc", "-std=gnu11", "-DZTROOT_HOST_TEST", "-DZTROOT_NO_NAMESPACE", "-D_FILE_OFFSET_BITS=64",
                "-Wall", "-Wextra", "-Werror", "-o", binary.path) + sources,
        ).redirectErrorStream(true).start()
        val text = compile.inputStream.bufferedReader().readText()
        assertEquals(text, 0, compile.waitFor())
        return binary
    }

    /** Runs `ztroot [args]` with [environment] as its whole environment and [stdin] on standard input. */
    fun run(
        args: List<String>,
        stdin: ByteArray = ByteArray(0),
        environment: Map<String, String> = emptyMap(),
        directory: File? = null,
    ): Result {
        val process = ProcessBuilder(listOf(program().path) + args).apply {
            environment().clear()
            environment().putAll(environment)
            directory?.let { directory(it) }
        }.start()
        val errors = StringBuilder()
        val errorReader = Thread { errors.append(process.errorStream.bufferedReader().readText()) }.also { it.start() }
        val writer = Thread { process.outputStream.use { it.write(stdin) } }.also { it.start() }
        val stdout = process.inputStream.readBytes()
        writer.join()
        errorReader.join()
        return Result(process.waitFor(), stdout, errors.toString())
    }
}
