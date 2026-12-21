package com.rennv.moviebox

import android.app.AlertDialog
import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MovieBooXPlugin : Plugin() {
    override fun load(context: Context) {
        MovieBooXProvider.appContext = context.applicationContext
        registerMainAPI(MovieBooXProvider())
        openSettings = { ctx -> showSettings(ctx) }
    }

    private fun showSettings(context: Context) {
        MovieBooXProvider.appContext = context.applicationContext
        val prefs = context.getSharedPreferences("moviebox_tasirin", Context.MODE_PRIVATE)
        val sections = MovieBooXProvider.SECTIONS
        val order = prefs.getString("section_order", null)?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        val sorted = sections.sortedBy { (key, _) -> order.indexOf(key).let { if (it < 0) Int.MAX_VALUE else it } }
        val validKeys = sections.map { it.first }.toSet()
        val hidden = if (prefs.getInt("section_schema", 0) < 2) ((prefs.getStringSet("section_hidden", null) ?: emptySet()) + MovieBooXProvider.DEFAULT_HIDDEN).filter { it in validKeys }.toMutableSet() else (prefs.getStringSet("section_hidden", null) ?: MovieBooXProvider.DEFAULT_HIDDEN).filter { it in validKeys }.toMutableSet()
        val labels = sorted.map { it.second }.toTypedArray()
        val checked = sorted.map { it.first !in hidden }.toBooleanArray()
        AlertDialog.Builder(context)
            .setTitle("Kategori MovieBox Tasirin")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (isChecked) hidden.remove(sorted[which].first) else hidden.add(sorted[which].first)
            }
            .setPositiveButton("Simpan") { _, _ ->
                if (hidden.size < sections.size) prefs.edit().putStringSet("section_hidden", hidden).putInt("section_schema", 2).apply()
            }
            .setNeutralButton("Atur urutan") { _, _ -> if (hidden.size < sections.size) prefs.edit().putStringSet("section_hidden", hidden).putInt("section_schema", 2).apply(); showOrderDialog(context) }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showOrderDialog(context: Context) {
        val prefs = context.getSharedPreferences("moviebox_tasirin", Context.MODE_PRIVATE)
        val sections = MovieBooXProvider.SECTIONS
        val order = prefs.getString("section_order", null)?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
        val sorted = sections.sortedBy { (key, _) -> order.indexOf(key).let { if (it < 0) Int.MAX_VALUE else it } }
        AlertDialog.Builder(context)
            .setTitle("Ketuk kategori untuk pindah ke atas")
            .setItems(sorted.map { it.second }.toTypedArray()) { _, which ->
                val keys = sorted.map { it.first }.toMutableList()
                val picked = keys.removeAt(which)
                keys.add(0, picked)
                prefs.edit().putString("section_order", keys.joinToString(",")).apply()
                showOrderDialog(context)
            }
            .setPositiveButton("Selesai", null)
            .setNegativeButton("Reset") { _, _ ->
                prefs.edit().remove("section_order").apply()
            }
            .show()
    }
}
