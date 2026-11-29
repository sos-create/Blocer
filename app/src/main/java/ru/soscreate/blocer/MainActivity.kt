package ru.soscreate.blocer

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var appList: LinearLayout
    private lateinit var connectButton: Button
    private lateinit var blockButton: Button

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private val blocked = linkedSetOf<String>()

    private var privilegedManager: IPrivilegedAppManager? = null
    private var bindingRequested = false
    private var serviceBound = false
    private var operationRunning = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, PrivilegedService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("blocer")
            .tag("blocer-privileged-manager-v1")
            .version(1)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            privilegedManager = binder?.let { IPrivilegedAppManager.Stub.asInterface(it) }
            bindingRequested = false
            serviceBound = privilegedManager != null
            updateStatus()
            renderBlockedApps()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            privilegedManager = null
            bindingRequested = false
            serviceBound = false
            updateStatus()
            renderBlockedApps()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread {
            updateStatus()
            if (hasShizukuPermission()) bindPrivilegedService()
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            privilegedManager = null
            bindingRequested = false
            serviceBound = false
            updateStatus()
            renderBlockedApps()
        }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_SHIZUKU_PERMISSION) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    bindPrivilegedService()
                } else {
                    toast("Разрешение Shizuku не выдано.")
                    updateStatus()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reloadBlocked()
        buildUi()

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)

        renderBlockedApps()
        updateStatus()
        if (hasShizukuPermission()) bindPrivilegedService()
    }

    override fun onResume() {
        super.onResume()
        reloadBlocked()
        if (::appList.isInitialized) renderBlockedApps()
        if (::status.isInitialized) updateStatus()
        if (privilegedManager == null && hasShizukuPermission()) bindPrivilegedService()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        if ((serviceBound || bindingRequested) && Shizuku.pingBinder()) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        }
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 16)
        }

        root.addView(TextView(this).apply {
            text = "Blocer"
            textSize = 28f
            setTextColor(0xFF172033.toInt())
        })

        root.addView(TextView(this).apply {
            text = "Полное системное отключение выбранных приложений."
            textSize = 15f
            setPadding(0, 8, 0, 8)
        })

        root.addView(TextView(this).apply {
            text = "Отключённое приложение не запускается, его службы и фоновые компоненты не работают, интернет и геолокация ему недоступны. Требуется Shizuku или root."
            textSize = 13f
            setPadding(0, 0, 0, 14)
        })

        status = TextView(this).apply {
            textSize = 14f
            setPadding(0, 4, 0, 12)
        }
        root.addView(status)

        connectButton = Button(this).apply {
            text = "Подключить Shizuku"
            setOnClickListener { connectShizuku() }
        }
        root.addView(connectButton)

        blockButton = Button(this).apply {
            text = "Выбрать и полностью отключить приложения"
            setOnClickListener {
                if (privilegedManager == null) {
                    connectShizuku()
                    toast("Сначала подключи Shizuku, затем повтори выбор.")
                } else {
                    showAppPicker()
                }
            }
        }
        root.addView(blockButton)

        root.addView(TextView(this).apply {
            text = "Полностью отключённые приложения"
            textSize = 18f
            setPadding(0, 18, 0, 8)
        })

        val scroll = ScrollView(this)
        appList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(appList)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)
    }

    private fun reloadBlocked() {
        blocked.clear()
        blocked.addAll(prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty())
    }

    private fun installedApps(): List<ApplicationInfo> =
        packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { info ->
                info.packageName != packageName &&
                    info.packageName != SHIZUKU_PACKAGE &&
                    info.enabled &&
                    (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0
            }
            .sortedBy { packageManager.getApplicationLabel(it).toString().lowercase() }

    private fun showAppPicker() {
        val apps = installedApps().filter { it.packageName !in blocked }
        if (apps.isEmpty()) {
            toast("Нет доступных приложений для отключения.")
            return
        }

        val labels = apps.map {
            "${packageManager.getApplicationLabel(it)}  (${it.packageName})"
        }.toTypedArray()
        val checked = BooleanArray(apps.size)

        AlertDialog.Builder(this)
            .setTitle("Что полностью отключить?")
            .setMultiChoiceItems(labels, checked) { _, index, isChecked ->
                checked[index] = isChecked
            }
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Отключить") { _, _ ->
                val selected = apps.filterIndexed { index, _ -> checked[index] }
                    .map { it.packageName }
                if (selected.isNotEmpty()) confirmDisable(selected)
            }
            .show()
    }

    private fun confirmDisable(packages: List<String>) {
        AlertDialog.Builder(this)
            .setTitle("Полностью отключить приложения?")
            .setMessage(
                "Будут остановлены и отключены сами приложения, а не только их интернет. " +
                    "Они не смогут запускаться и выполнять фоновые действия, пока ты не нажмёшь «Включить» в Blocer. " +
                    "Данные приложений не удаляются."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Полностью отключить") { _, _ ->
                changePackages(packages, disable = true)
            }
            .show()
    }

    private fun renderBlockedApps() {
        appList.removeAllViews()
        if (blocked.isEmpty()) {
            appList.addView(TextView(this).apply {
                text = "Пока ничего не отключено."
                setPadding(0, 12, 0, 12)
            })
            return
        }

        blocked.toList().forEach { appPackage ->
            val info = runCatching {
                packageManager.getApplicationInfo(
                    appPackage,
                    PackageManager.MATCH_DISABLED_COMPONENTS
                )
            }.getOrNull()
            val label = info?.let { packageManager.getApplicationLabel(it).toString() } ?: appPackage

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 8, 0, 8)
            }

            row.addView(TextView(this).apply {
                text = "$label\n$appPackage\nОтключено"
                textSize = 13f
            }, LinearLayout.LayoutParams(0, -2, 1f))

            row.addView(Button(this).apply {
                text = "Включить"
                isEnabled = privilegedManager != null && !operationRunning
                setOnClickListener { confirmEnable(appPackage, label) }
            })

            appList.addView(row)
            appList.addView(View(this).apply {
                setBackgroundColor(0xFFE0E3E8.toInt())
            }, LinearLayout.LayoutParams(-1, 1))
        }
    }

    private fun confirmEnable(appPackage: String, label: String) {
        AlertDialog.Builder(this)
            .setTitle("Включить приложение?")
            .setMessage("$label снова сможет запускаться и выполнять фоновые действия.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Включить") { _, _ ->
                changePackages(listOf(appPackage), disable = false)
            }
            .show()
    }

    private fun changePackages(packages: List<String>, disable: Boolean) {
        val manager = privilegedManager
        if (manager == null) {
            connectShizuku()
            toast("Нет соединения с Shizuku.")
            return
        }
        if (operationRunning) return

        operationRunning = true
        setButtonsEnabled(false)
        status.text = if (disable) "Отключаю приложения…" else "Включаю приложения…"

        Thread {
            val messages = mutableListOf<String>()

            for (appPackage in packages) {
                try {
                    val result: String
                    if (disable) {
                        val oldState = packageManager.getApplicationEnabledSetting(appPackage)
                        persistPendingDisable(appPackage, oldState)
                        result = manager.setPackageEnabledState(
                            appPackage,
                            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                        )
                        if (!result.startsWith("OK:")) {
                            removeBlockedRecord(appPackage)
                            messages.add("$appPackage — ошибка: ${result.removePrefix("ERR:")}")
                        } else {
                            messages.add("$appPackage — полностью отключено")
                        }
                    } else {
                        val oldState = prefs.getInt(
                            previousStateKey(appPackage),
                            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                        )
                        result = manager.setPackageEnabledState(appPackage, oldState)
                        if (!result.startsWith("OK:")) {
                            messages.add("$appPackage — ошибка: ${result.removePrefix("ERR:")}")
                        } else {
                            removeBlockedRecord(appPackage)
                            messages.add("$appPackage — включено")
                        }
                    }
                } catch (e: Throwable) {
                    if (disable) {
                        messages.add("$appPackage — операция прервана: ${e.message ?: e.javaClass.simpleName}")
                    } else {
                        messages.add("$appPackage — ошибка включения: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }

            runOnUiThread {
                operationRunning = false
                reloadBlocked()
                renderBlockedApps()
                setButtonsEnabled(true)
                updateStatus()
                AlertDialog.Builder(this)
                    .setTitle("Результат")
                    .setMessage(messages.joinToString("\n"))
                    .setPositiveButton("ОК", null)
                    .show()
            }
        }.start()
    }

    private fun persistPendingDisable(appPackage: String, oldState: Int) {
        val updated = prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty().toMutableSet()
        updated.add(appPackage)
        prefs.edit()
            .putInt(previousStateKey(appPackage), oldState)
            .putStringSet(KEY_BLOCKED, updated)
            .commit()
    }

    private fun removeBlockedRecord(appPackage: String) {
        val updated = prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty().toMutableSet()
        updated.remove(appPackage)
        prefs.edit()
            .putStringSet(KEY_BLOCKED, updated)
            .remove(previousStateKey(appPackage))
            .commit()
    }

    private fun previousStateKey(appPackage: String) = "previous_state:$appPackage"

    private fun connectShizuku() {
        if (!Shizuku.pingBinder()) {
            showShizukuSetup()
            return
        }
        if (Shizuku.isPreV11()) {
            toast("Обнови Shizuku: нужна версия API 11 или новее.")
            return
        }
        try {
            if (hasShizukuPermission()) {
                bindPrivilegedService()
            } else if (Shizuku.shouldShowRequestPermissionRationale()) {
                AlertDialog.Builder(this)
                    .setTitle("Нужно разрешение Shizuku")
                    .setMessage("Открой Shizuku, разреши доступ для Blocer и нажми «Подключить Shizuku» ещё раз.")
                    .setPositiveButton("Открыть Shizuku") { _, _ -> openShizukuApp() }
                    .setNegativeButton("Закрыть", null)
                    .show()
            } else {
                Shizuku.requestPermission(REQUEST_SHIZUKU_PERMISSION)
            }
        } catch (e: Throwable) {
            toast("Ошибка подключения Shizuku: ${e.message}")
        }
        updateStatus()
    }

    private fun hasShizukuPermission(): Boolean = try {
        Shizuku.pingBinder() &&
            !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun bindPrivilegedService() {
        if (bindingRequested || privilegedManager != null) return
        try {
            bindingRequested = true
            updateStatus()
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (e: Throwable) {
            bindingRequested = false
            updateStatus()
            toast("Не удалось запустить привилегированный модуль: ${e.message}")
        }
    }

    private fun showShizukuSetup() {
        val installed = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) != null
        val message = if (installed) {
            "Shizuku установлено, но его служба сейчас не запущена. Открой Shizuku, запусти службу через «Беспроводную отладку» и вернись сюда."
        } else {
            "Установи Shizuku. На Android 11 и новее запусти его через «Для разработчиков → Беспроводная отладка → Сопряжение». Затем вернись в Blocer и нажми «Подключить Shizuku». На устройствах без беспроводной отладки потребуется запуск через ADB с компьютера."
        }

        AlertDialog.Builder(this)
            .setTitle("Требуется Shizuku")
            .setMessage(message)
            .setPositiveButton(if (installed) "Открыть Shizuku" else "Скачать Shizuku") { _, _ ->
                if (installed) openShizukuApp() else openUrl(SHIZUKU_DOWNLOAD)
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun openShizukuApp() {
        val launch = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        if (launch != null) startActivity(launch) else openUrl(SHIZUKU_DOWNLOAD)
    }

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { toast("Не удалось открыть ссылку.") }
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        connectButton.isEnabled = enabled
        blockButton.isEnabled = enabled && privilegedManager != null
        renderBlockedApps()
    }

    private fun updateStatus() {
        if (!::status.isInitialized) return
        val shizukuState = when {
            !Shizuku.pingBinder() -> "Shizuku не запущен"
            Shizuku.isPreV11() -> "Shizuku устарел — требуется API 11+"
            !hasShizukuPermission() -> "Shizuku запущен, ожидается разрешение"
            privilegedManager != null -> "Полномочия получены — готово к отключению приложений"
            bindingRequested -> "Подключение привилегированного модуля…"
            else -> "Shizuku доступен — нажми «Подключить Shizuku»"
        }
        status.text = "Состояние: $shizukuState\nОтключено приложений: ${blocked.size}"
        if (::connectButton.isInitialized) {
            connectButton.text = if (privilegedManager != null) "Shizuku подключён" else "Подключить Shizuku"
        }
        if (::blockButton.isInitialized) {
            blockButton.isEnabled = privilegedManager != null && !operationRunning
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val PREFS_NAME = "blocer"
        private const val KEY_BLOCKED = "blocked_packages"
        private const val REQUEST_SHIZUKU_PERMISSION = 701
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_DOWNLOAD = "https://shizuku.rikka.app/download/"
    }
}
