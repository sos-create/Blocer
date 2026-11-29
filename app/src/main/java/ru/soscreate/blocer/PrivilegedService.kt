package ru.soscreate.blocer

import android.content.pm.PackageManager
import java.util.concurrent.TimeUnit

/**
 * Executed by Shizuku as Android shell/root. Only a narrowly scoped package
 * state operation is exposed; the normal app cannot submit arbitrary commands.
 */
class PrivilegedService : IPrivilegedAppManager.Stub() {

    override fun setPackageEnabledState(packageName: String, state: Int): String {
        if (!PACKAGE_NAME.matches(packageName)) {
            return "ERR:Некорректное имя пакета."
        }
        if (packageName in PROTECTED_PACKAGES || packageName.startsWith("android.")) {
            return "ERR:Этот системный пакет защищён от отключения."
        }

        val userResult = runCommand(listOf("am", "get-current-user"))
        if (userResult.exitCode != 0) {
            return "ERR:Не удалось определить активного пользователя: ${userResult.output}"
        }
        val userId = userResult.output.trim().lineSequence()
            .map { it.trim() }
            .firstOrNull { it.matches(Regex("\\d+")) }
            ?: return "ERR:Android не вернул ID активного пользователя."

        val action = when (state) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> "default-state"
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> "enable"
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> "disable"
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> "disable-user"
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> "disable-until-used"
            else -> return "ERR:Неподдерживаемое состояние приложения."
        }

        val pmResult = runCommand(listOf("pm", action, "--user", userId, packageName))
        if (pmResult.exitCode != 0) {
            return "ERR:Package Manager отказал: ${pmResult.output}"
        }

        val disabling = state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED

        if (disabling) {
            val stopResult = runCommand(listOf("am", "force-stop", "--user", userId, packageName))
            if (stopResult.exitCode != 0) {
                return "OK:Пакет отключён Package Manager. Дополнительная остановка процесса ограничена прошивкой: ${stopResult.output}"
            }
        }

        val filter = if (disabling) "-d" else "-e"
        val verify = runCommand(
            listOf("pm", "list", "packages", filter, "--user", userId, packageName)
        )
        val found = verify.output.lineSequence().any {
            it.trim() == "package:$packageName"
        }
        if (verify.exitCode != 0 || !found) {
            return "ERR:Android не подтвердил смену состояния. Ответ: ${verify.output}"
        }

        return "OK:${pmResult.output.trim().ifEmpty { "Состояние приложения изменено." }}"
    }

    private fun runCommand(args: List<String>): CommandResult {
        return try {
            val process = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()

            val completed = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                return CommandResult(-1, "Команда превысила время ожидания.")
            }

            val output = process.inputStream.bufferedReader().use { it.readText() }
            CommandResult(process.exitValue(), output.trim())
        } catch (e: Throwable) {
            CommandResult(-1, e.message ?: e.javaClass.simpleName)
        }
    }

    private data class CommandResult(val exitCode: Int, val output: String)

    companion object {
        private val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
        private const val COMMAND_TIMEOUT_SECONDS = 15L

        private val PROTECTED_PACKAGES = setOf(
            "ru.soscreate.blocer",
            "moe.shizuku.privileged.api",
            "com.android.systemui",
            "com.android.settings",
            "com.android.phone",
            "com.android.providers.settings",
            "com.android.providers.telephony",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.shell",
            "com.google.android.gms",
            "com.google.android.gsf"
        )
    }
}
