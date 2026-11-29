package ru.soscreate.blocer

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.VpnService
import android.os.Bundle
import android.provider.Settings
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private val blocked = linkedSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reloadBlocked()
        buildUi()
        renderList()
        updateStatus()
    }

    override fun onResume() {
        super.onResume()
        reloadBlocked()
        if (::list.isInitialized) renderList()
        if (::status.isInitialized) updateStatus()
    }

    private fun reloadBlocked() {
        blocked.clear()
        blocked.addAll(prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty())
    }

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 16)
        }
        root.addView(TextView(this).apply {
            text = "Blocer"
            textSize = 28f
            setTextColor(0xFF172033.toInt())
        })
        root.addView(TextView(this).apply {
            text = "Изоляция приложений от интернета и быстрый доступ к настройкам разрешений."
            textSize = 14f
            setPadding(0, 6, 0, 16)
        })
        status = TextView(this).apply { textSize = 15f; setPadding(0, 4, 0, 12) }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "Добавить приложение"
            setOnClickListener { showAppPicker() }
        })
        root.addView(Button(this).apply {
            text = "Включить блокировку интернета"
            setOnClickListener { requestVpn() }
        })
        root.addView(Button(this).apply {
            text = "Настроить постоянную работу / выключить VPN"
            setOnClickListener { showAlwaysOnHelp() }
        })
        root.addView(TextView(this).apply {
            text = "Изолированные приложения"
            textSize = 18f
            setPadding(0, 18, 0, 8)
        })
        val scroll = ScrollView(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun installedApps(): List<ApplicationInfo> =
        packageManager.getInstalledApplications(0)
            .filter { it.packageName != packageName }
            .sortedBy { packageManager.getApplicationLabel(it).toString().lowercase() }

    private fun showAppPicker() {
        val apps = installedApps().filter { it.packageName !in blocked }
        if (apps.isEmpty()) {
            Toast.makeText(this, "Нет приложений для добавления", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = apps.map { packageManager.getApplicationLabel(it).toString() }.toTypedArray()
        val selected = BooleanArray(apps.size)
        AlertDialog.Builder(this)
            .setTitle("Выберите приложения")
            .setMultiChoiceItems(labels, selected) { _, which, checked -> selected[which] = checked }
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Добавить") { _, _ ->
                apps.forEachIndexed { index, info -> if (selected[index]) blocked.add(info.packageName) }
                saveAndRefresh()
            }
            .show()
    }

    private fun renderList() {
        list.removeAllViews()
        if (blocked.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Список пуст. Нажмите «Добавить приложение»."
                setPadding(0, 12, 0, 12)
            })
            return
        }
        blocked.toList().forEach { appPackage ->
            val info = runCatching { packageManager.getApplicationInfo(appPackage, 0) }.getOrNull()
            val label = info?.let { packageManager.getApplicationLabel(it).toString() } ?: appPackage
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 6, 0, 6)
            }
            val title = TextView(this).apply {
                text = "$label\n$appPackage"
                textSize = 14f
            }
            row.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                text = "Разрешить"
                setOnClickListener {
                    blocked.remove(appPackage)
                    saveAndRefresh()
                }
            })
            row.addView(Button(this).apply {
                text = "Геолокация"
                setOnClickListener { openAppSettings(appPackage) }
            })
            list.addView(row)
            list.addView(View(this).apply {
                setBackgroundColor(0xFFE0E3E8.toInt())
            }, LinearLayout.LayoutParams(-1, 1))
        }
    }

    private fun openAppSettings(appPackage: String) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$appPackage"))
        startActivity(intent)
        Toast.makeText(this, "В разрешениях приложения отключите «Местоположение».", Toast.LENGTH_LONG).show()
    }

    private fun saveAndRefresh() {
        // Persist before asking Android to restart/reconfigure the always-on VPN service.
        prefs.edit().putStringSet(KEY_BLOCKED, blocked.toSet()).commit()
        renderList()
        if (prefs.getBoolean(KEY_VPN_ENABLED, false)) startIsolationVpn()
    }

    private fun requestVpn() {
        if (blocked.isEmpty()) {
            Toast.makeText(this, "Сначала добавьте приложение", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = VpnService.prepare(this)
        if (intent != null) startActivityForResult(intent, REQUEST_VPN)
        else startIsolationVpn()
    }

    @Deprecated("Activity result API kept compatible with the minimal project")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN && resultCode == RESULT_OK) startIsolationVpn()
    }

    private fun startIsolationVpn() {
        val serviceIntent = Intent(this, IsolationVpnService::class.java).apply {
            action = IsolationVpnService.ACTION_START
            putStringArrayListExtra(IsolationVpnService.EXTRA_PACKAGES, ArrayList(blocked))
        }
        try {
            startForegroundService(serviceIntent)
            // Reflect the launch request immediately; the service clears this flag if setup fails.
            prefs.edit().putBoolean(KEY_VPN_ENABLED, true).apply()
        } catch (_: Exception) {
            prefs.edit().putBoolean(KEY_VPN_ENABLED, false).apply()
            Toast.makeText(this, "Не удалось запустить VPN-службу.", Toast.LENGTH_LONG).show()
        }
        updateStatus()
    }

    private fun showAlwaysOnHelp() {
        AlertDialog.Builder(this)
            .setTitle("Постоянная работа Blocer")
            .setMessage(
                "Откройте настройки VPN, выберите Blocer и включите «Постоянная VPN» (Always-on VPN). " +
                    "После этого Android сам будет запускать фильтр после перезагрузки и восстанавливать его, " +
                    "если служба будет остановлена.\n\n" +
                    "Не включайте «Блокировать подключения без VPN» (VPN lockdown): " +
                    "Blocer блокирует только выбранные приложения, а lockdown может отключить интернет у остальных."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Открыть настройки") { _, _ -> openVpnSettings() }
            .show()
    }

    private fun openVpnSettings() {
        try {
            startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
        } catch (_: Exception) {
            Toast.makeText(this, "Откройте Настройки Android → VPN вручную.", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateStatus() {
        status.text = if (prefs.getBoolean(KEY_VPN_ENABLED, false)) {
            "Статус: фильтр запущен. Для автозапуска после перезагрузки включите «Постоянная VPN» в настройках Android."
        } else {
            "Статус: фильтр выключен."
        }
    }

    companion object {
        private const val PREFS_NAME = "blocer"
        private const val KEY_BLOCKED = "blocked_packages"
        private const val KEY_VPN_ENABLED = "vpn_enabled"
        private const val REQUEST_VPN = 701
    }
}
