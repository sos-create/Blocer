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
    private val prefs by lazy { getSharedPreferences("blocer", MODE_PRIVATE) }
    private val blocked = linkedSetOf<String>()
    private var vpnActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        blocked.addAll(prefs.getStringSet(KEY_BLOCKED, emptySet()).orEmpty())
        buildUi()
        renderList()
        updateStatus()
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
            text = "Изоляция приложений от сети и быстрый доступ к настройкам разрешений."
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
            text = "Выключить блокировку"
            setOnClickListener {
                stopService(Intent(this@MainActivity, IsolationVpnService::class.java))
                vpnActive = false
                updateStatus()
            }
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
        blocked.toList().forEach { packageName ->
            val info = runCatching { packageManager.getApplicationInfo(packageName, 0) }.getOrNull()
            val label = info?.let { packageManager.getApplicationLabel(it).toString() } ?: packageName
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 6, 0, 6)
            }
            val title = TextView(this).apply {
                text = "$label\n$packageName"
                textSize = 14f
            }
            row.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(Button(this).apply {
                text = "Разрешить"
                setOnClickListener {
                    blocked.remove(packageName)
                    saveAndRefresh()
                }
            })
            row.addView(Button(this).apply {
                text = "Геолокация"
                setOnClickListener { openAppSettings(packageName) }
            })
            list.addView(row)
            val divider = View(this).apply { setBackgroundColor(0xFFE0E3E8.toInt()) }
            list.addView(divider, LinearLayout.LayoutParams(-1, 1))
        }
    }

    private fun openAppSettings(packageName: String) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        startActivity(intent)
        Toast.makeText(this, "В разрешениях приложения отключите «Местоположение».", Toast.LENGTH_LONG).show()
    }

    private fun saveAndRefresh() {
        prefs.edit().putStringSet(KEY_BLOCKED, blocked.toSet()).apply()
        renderList()
        if (vpnActive) startIsolationVpn()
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
        val intent = Intent(this, IsolationVpnService::class.java).apply {
            action = IsolationVpnService.ACTION_START
            putStringArrayListExtra(IsolationVpnService.EXTRA_PACKAGES, ArrayList(blocked))
        }
        startForegroundService(intent)
        vpnActive = true
        updateStatus()
    }

    private fun updateStatus() {
        status.text = if (vpnActive) "Статус: VPN-фильтр запущен. Выбранные приложения направляются в блокирующий туннель."
        else "Статус: блокировка выключена."
    }

    companion object {
        private const val KEY_BLOCKED = "blocked_packages"
        private const val REQUEST_VPN = 701
    }
}
