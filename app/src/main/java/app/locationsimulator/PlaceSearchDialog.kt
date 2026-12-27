package app.locationsimulator

import android.app.Activity
import android.app.AlertDialog
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

internal class PlaceSearchDialog(private val activity: Activity, private val select: (Place) -> Unit) {
    private var lastRequest = -2000L
    private var inFlight = false

    fun show() {
        val field = EditText(activity).apply {
            hint = "例如 上海虹桥站、Tokyo Station"
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val note = TextView(activity).apply { text = "可输入地标、商户、街道或详细地址" }
        val list = ListView(activity).apply { visibility = View.GONE }
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(field)
            addView(note)
            addView(list, LinearLayout.LayoutParams(-1, dp(280)))
        }
        val dialog = AlertDialog.Builder(activity).setTitle("搜索地点").setView(outer)
            .setNegativeButton("取消", null).setPositiveButton("搜索", null).create()
        dialog.setOnShowListener {
            val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun search() {
                val query = field.text.toString().trim()
                if (query.length !in 2..160) {
                    field.error = "请输入 2–160 个字符"
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (inFlight || now - lastRequest < 1200) return
                inFlight = true
                lastRequest = now
                button.isEnabled = false
                list.visibility = View.GONE
                note.text = "正在搜索…"
                activity.getSystemService(InputMethodManager::class.java)
                    .hideSoftInputFromWindow(field.windowToken, 0)
                Thread {
                    val result = runCatching { searchPlaces(query) }
                    activity.runOnUiThread {
                        inFlight = false
                        if (!dialog.isShowing || activity.isDestroyed) return@runOnUiThread
                        button.isEnabled = true
                        val places = result.getOrElse {
                            note.text = "搜索服务暂不可用，可重试或直接在地图上选点"
                            return@runOnUiThread
                        }
                        note.text = if (places.isEmpty()) "没有匹配地点，可加上城市或试试当地语言"
                            else "点按搜索结果设置模拟点"
                        if (places.isEmpty()) return@runOnUiThread
                        val labels = places.map {
                            if (it.address.isNotEmpty()) "${it.title}\n${it.address}" else it.title
                        }
                        list.adapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1, labels)
                        list.visibility = View.VISIBLE
                        list.setOnItemClickListener { _, _, index, _ ->
                            dialog.dismiss()
                            select(places[index])
                        }
                    }
                }.start()
            }
            button.setOnClickListener { search() }
            field.setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) { search(); true } else false
            }
        }
        dialog.show()
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + .5f).toInt()
}
