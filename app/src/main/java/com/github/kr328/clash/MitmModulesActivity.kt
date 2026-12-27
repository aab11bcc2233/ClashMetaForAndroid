package com.github.kr328.clash

import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.github.kr328.clash.common.log.DiagLog
import com.github.kr328.clash.core.model.MitmModuleEntry
import com.github.kr328.clash.core.model.MitmModuleStore
import com.github.kr328.clash.mitm.MitmModuleFetcher
import com.github.kr328.clash.util.clashDir
import com.github.kr328.clash.util.withClash
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Minimal MITM module manager: add by URL, enable/disable, update,
 * delete. Modules are stored via [MitmModuleStore] and pushed to the
 * kernel through IClashManager.reloadMitmModules; kernels without
 * Capability.Mitm no-op with a toast. Rule-only modules run with
 * decrypt-tls off, so no certificate is involved.
 */
class MitmModulesActivity : AppCompatActivity(), CoroutineScope by MainScope() {
    private lateinit var listLayout: LinearLayout
    private lateinit var presetLayout: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "MITM Modules"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        presetLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(presetLayout)
        root.addView(Button(this).apply {
            text = "Add module from URL"
            setOnClickListener { showAddDialog() }
        })
        root.addView(Button(this).apply {
            text = "Update all enabled"
            setOnClickListener { updateAll() }
        })
        listLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(ScrollView(this).apply { addView(listLayout) })
        // Edge-to-edge is enforced on recent Android; keep the buttons
        // below the status bar.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val pad = (16 * resources.displayMetrics.density).toInt()
            view.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
            insets
        }
        setContentView(root)
        refreshList()
    }

    override fun onDestroy() {
        cancel()
        super.onDestroy()
    }

    private fun refreshList() {
        refreshPreset()
        listLayout.removeAllViews()
        val entries = MitmModuleStore.list(clashDir)
        if (entries.isEmpty()) {
            listLayout.addView(TextView(this).apply {
                text = "No modules. Add one by URL (Surge .sgmodule / Loon .lpx)."
            })
            return
        }
        for (entry in entries) listLayout.addView(moduleRow(entry))
    }

    private fun moduleRow(entry: MitmModuleEntry): LinearLayout {
        val updated = if (entry.updatedAt > 0)
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(entry.updatedAt))
        else "never"
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = (8 * resources.displayMetrics.density).toInt()
            setPadding(0, pad, 0, pad)
            addView(LinearLayout(this@MitmModulesActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(this@MitmModulesActivity).apply {
                    text = entry.name
                    textSize = 16f
                })
                addView(TextView(this@MitmModulesActivity).apply {
                    text = "${entry.url}\nUpdated: $updated"
                    textSize = 12f
                })
            })
            addView(Switch(this@MitmModulesActivity).apply {
                isChecked = entry.enabled
                setOnCheckedChangeListener { _, checked ->
                    MitmModuleStore.setEnabled(clashDir, entry.id, checked)
                    pushToKernel()
                }
            })
            addView(Button(this@MitmModulesActivity).apply {
                text = "Delete"
                setOnClickListener {
                    MitmModuleStore.remove(clashDir, entry.id)
                    DiagLog.log("mitm", "module removed: ${entry.name}")
                    pushToKernel()
                    refreshList()
                }
            })
        }
    }

    private fun showAddDialog() {
        val input = EditText(this).apply {
            hint = "https://example.org/module.lpx"
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Add MITM module")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) addModule(url)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addModule(url: String) {
        launch {
            try {
                val entry = withContext(Dispatchers.IO) {
                    MitmModuleFetcher.addOrUpdate(clashDir, url)
                }
                Toast.makeText(this@MitmModulesActivity,
                    "Module added: ${entry.name}", Toast.LENGTH_SHORT).show()
                pushToKernel()
                refreshList()
            } catch (e: Exception) {
                DiagLog.log("mitm", "add module failed: $url", e)
                Toast.makeText(this@MitmModulesActivity,
                    "Add failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateAll() {
        launch {
            val changed = withContext(Dispatchers.IO) {
                MitmModuleFetcher.refreshEnabled(clashDir)
            }
            Toast.makeText(this@MitmModulesActivity,
                if (changed) "Modules updated" else "Modules already up to date",
                Toast.LENGTH_SHORT).show()
            if (changed) pushToKernel()
            refreshList()
        }
    }

    private fun pushToKernel() {
        launch {
            runCatching { withClash { reloadMitmModules() } }
                .onFailure {
                    DiagLog.log("mitm", "kernel reload skipped (service not up)", it)
                }
        }
    }

    /** One-tap preset: HTTPDNS拦截器 (kelee). Stored as a normal module
     *  record matched by URL, so update/delete/enable reuse the usual
     *  paths; deleting it just returns this section to "not added". */
    private fun refreshPreset() {
        presetLayout.removeAllViews()
        val existing = MitmModuleStore.list(clashDir)
            .firstOrNull { it.url == PRESET_HTTPDNS_URL }
        presetLayout.addView(TextView(this).apply {
            text = "Preset: HTTPDNS拦截器 (kelee)"
            textSize = 16f
        })
        if (existing == null) {
            presetLayout.addView(Button(this).apply {
                text = "Add HTTPDNS拦截器"
                setOnClickListener { addModule(PRESET_HTTPDNS_URL) }
            })
        } else {
            presetLayout.addView(TextView(this).apply {
                text = if (existing.enabled) "Added, enabled" else "Added, disabled"
                textSize = 12f
            })
            presetLayout.addView(Button(this).apply {
                text = "Delete HTTPDNS拦截器"
                setOnClickListener {
                    MitmModuleStore.remove(clashDir, existing.id)
                    DiagLog.log("mitm", "preset module removed: ${existing.name}")
                    pushToKernel()
                    refreshList()
                }
            })
        }
    }

    private companion object {
        const val PRESET_HTTPDNS_URL =
            "https://cdn.jsdelivr.net/gh/General74110/Scripts@master/Loon/Plugins/kelee/Block_HTTPDNS.lpx"
    }
}
