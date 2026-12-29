package app.locationsimulator

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.*
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.ceil

internal class RouteLibraryUi(
    private val activity: Activity,
    private val play: (Long) -> Unit,
    private val active: () -> Boolean,
    private val activeRecord: () -> Long,
    private val notify: (String) -> Unit
) {
    companion object {
        const val IMPORT = 4
        const val EXPORT = 5
    }

    private val store by lazy { RouteLibrary.open(activity) }
    private val worker = Executors.newSingleThreadExecutor()
    var exportId = 0L

    fun close() { worker.shutdown() }

    fun show(): Unit = load("无法读取路线库", { store.listings() }) { routes ->
        val dialog = AlertDialog.Builder(activity).setTitle("本地路线库")
            .setNegativeButton("关闭", null).setPositiveButton("导入 GPX") { _, _ -> chooseImport() }
        if (routes.isEmpty()) {
            dialog.setMessage("选好点位后，可从工具菜单保存。也可以导入 GPX 文件。")
        } else {
            val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
            dialog.setItems(routes.map { entry ->
                val recent = if (entry.recent == 0L) "" else "\n最近使用 ${formatter.format(Date(entry.recent))}"
                "${if (entry.favorite) "★ " else ""}${entry.name}$recent"
            }.toTypedArray()) { _, index -> open(routes[index]) }
        }
        dialog.show()
    }

    private fun open(entry: RouteListing): Unit = load("无法读取这条路线", { requireNotNull(store.load(entry.id)) }) { route ->
        val actions = arrayOf("立即播放", "编辑名称与回放设置", if (entry.favorite) "取消收藏" else "收藏", "复制路线", "导出 GPX", "删除路线")
        val details = "${route.geometry.size} 个轨迹点 · ${kilometers(route.geometry)}" +
            if (route.geometry.size > 1) "\n${route.options.mode.label} · 预计 ${duration(ceil(route.estimatedSeconds()).toLong())}" else ""
        val choices = ListView(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1, actions)
        }
        val contents = column().apply {
            addView(text(details))
            addView(choices)
        }
        val dialog = AlertDialog.Builder(activity).setTitle(route.name).setView(contents)
            .setNegativeButton("返回路线库") { _, _ -> show() }.create()
        choices.setOnItemClickListener { _, _, index, _ ->
            dialog.dismiss()
            when (index) {
                0 -> if (active()) notify("请先停止当前模拟") else play(route.id)
                1 -> edit(route)
                2 -> load("无法更新收藏", { store.favorite(route.id, !entry.favorite) }) { show() }
                3 -> edit(route.copy(id = 0, name = "${route.name.take(76)} 副本"))
                4 -> chooseExport(route)
                5 -> AlertDialog.Builder(activity).setTitle("删除「${route.name}」？")
                    .setNegativeButton("取消", null).setPositiveButton("删除") { _, _ ->
                        load("无法删除路线", { store.delete(route.id) }) { show() }
                    }.show()
            }
        }
        dialog.show()
    }

    fun edit(route: SavedRoute) {
        val moving = route.geometry.size > 1
        var track = route.track
        val waypoints = route.waypoints.toMutableList()
        val content = column()
        val name = field(route.name).apply { filters = arrayOf(InputFilter.LengthFilter(80)); hint = "路线名称" }
        content.addView(name)
        val rate = field(route.kmh.toString(), decimal = true).apply { hint = "行进速度（km/h）" }
        val mode = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, RepeatMode.entries.map { it.label })
            setSelection(route.options.mode.ordinal)
            contentDescription = "播放方式"
        }
        val repeats = field(route.options.repeats.toString(), integer = true).apply { hint = "重复次数（1–20）" }
        val restore = CheckBox(activity).apply { text = "完成后停止模拟并恢复真实定位"; isChecked = route.options.restoreLocation }
        val stops = column(0)
        val pauseFields = mutableListOf<EditText>()

        fun savePauses(): Boolean {
            pauseFields.forEachIndexed { index, view ->
                val seconds = view.text.toString().trim().ifBlank { "0" }.toIntOrNull()
                if (seconds == null || seconds !in 0..3600) {
                    view.error = "请输入 0–3600 秒"
                    return false
                }
                waypoints[index] = waypoints[index].copy(pauseSeconds = seconds)
            }
            return true
        }

        fun displayStops() {
            stops.removeAllViews()
            pauseFields.clear()
            for ((index, waypoint) in waypoints.withIndex()) {
                val description = String.format(Locale.ROOT, "%d. %.5f, %.5f", index + 1, waypoint.point.lat, waypoint.point.lon)
                stops.addView(text(description))
                val seconds = field(waypoint.pauseSeconds.toString(), integer = true).apply {
                    hint = "停留秒数"
                    contentDescription = "第 ${index + 1} 点的停留秒数"
                }
                pauseFields.add(seconds)
                val row = LinearLayout(activity)
                row.addView(seconds, LinearLayout.LayoutParams(0, -2, 1f))
                if (index > 0 && !route.imported) row.addView(Button(activity).apply {
                    text = "上移"
                    contentDescription = "上移第 ${index + 1} 点"
                    setOnClickListener {
                        if (!savePauses()) return@setOnClickListener
                        fun move() {
                            waypoints.add(index - 1, waypoints.removeAt(index))
                            track = emptyList()
                            displayStops()
                        }
                        if (track.isEmpty()) move() else AlertDialog.Builder(activity).setTitle("调整途经点顺序")
                            .setMessage("换序后会按新的顺序直线连接各点。")
                            .setNegativeButton("取消", null).setPositiveButton("调整") { _, _ -> move() }.show()
                    }
                })
                stops.addView(row)
            }
        }

        if (moving) {
            content.addView(text("速度（km/h）"))
            content.addView(rate)
            content.addView(text("回放方式"))
            content.addView(mode)
            content.addView(text("重复次数（单次只走一程，往返一次包含去程与回程）"))
            content.addView(repeats)
            mode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                    repeats.isEnabled = position != RepeatMode.ONCE.ordinal
                }
            }
            content.addView(restore)
            content.addView(text("逐点停留（0–3600 秒）"))
            content.addView(stops)
            displayStops()
        }
        val dialog = AlertDialog.Builder(activity).setTitle(if (route.id == 0L) "保存到路线库" else "编辑路线")
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton("取消", null).setPositiveButton("保存", null).create()
        dialog.setOnShowListener {
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            save.setOnClickListener {
                val title = name.text.toString().trim()
                if (title.isEmpty()) { name.error = "请输入名称"; return@setOnClickListener }
                val kmh = TravelSpeed.parse(rate.text.toString())
                if (kmh == null) { rate.error = "速度范围为 0.1–350 km/h"; return@setOnClickListener }
                val repeatMode = RepeatMode.entries[mode.selectedItemPosition.coerceAtLeast(0)]
                val count = if (repeatMode == RepeatMode.ONCE) 1 else repeats.text.toString().toIntOrNull()
                if (count == null || count !in 1..20) { repeats.error = "请输入 1–20 次"; return@setOnClickListener }
                if (!savePauses()) return@setOnClickListener
                val edited = route.copy(name = title, waypoints = waypoints.toList(), track = track, kmh = kmh,
                    options = RouteOptions(repeatMode, count, restore.isChecked))
                save.isEnabled = false
                load("保存失败，请检查设备剩余空间", { store.save(edited) }, { save.isEnabled = true }) {
                    dialog.dismiss()
                    notify("路线已保存")
                    show()
                }
            }
        }
        dialog.show()
    }

    fun showHistory(): Unit = load("无法读取播放记录", { store.history() }) { records ->
        val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
        val current = activeRecord()
        val dialog = AlertDialog.Builder(activity).setTitle("播放记录").setNegativeButton("关闭", null)
        if (records.isEmpty()) dialog.setMessage("暂无播放记录") else {
            dialog.setItems(records.map { record ->
                val result = if (record.id == current) "运行中" else record.result
                val time = if (record.seconds > 0) " · ${duration(record.seconds)}" else ""
                "${record.name} · $result$time\n${date.format(Date(record.started))}"
            }.toTypedArray(), null)
            dialog.setPositiveButton("清空记录") { _, _ ->
                AlertDialog.Builder(activity).setTitle("清空本机播放记录？").setNegativeButton("取消", null)
                    .setPositiveButton("清空") { _, _ -> load("无法清空播放记录", { store.eraseHistory() }) { showHistory() } }.show()
            }
        }
        dialog.show()
    }

    @Suppress("DEPRECATION")
    private fun chooseImport() {
        val request = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        runCatching { activity.startActivityForResult(request, IMPORT) }.onFailure { notify("无法打开系统文件选择器") }
    }

    @Suppress("DEPRECATION")
    private fun chooseExport(route: SavedRoute) {
        exportId = route.id
        val filename = route.name.map { if (it.isISOControl() || it in "\\/:*?\"<>|") '_' else it }.joinToString("")
        val request = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/gpx+xml").putExtra(Intent.EXTRA_TITLE, "$filename.gpx")
        runCatching { activity.startActivityForResult(request, EXPORT) }.onFailure { notify("无法打开系统文件选择器") }
    }

    fun import(uri: Uri) = load("无法导入 GPX。请检查格式、坐标和文件大小", {
        requireNotNull(activity.contentResolver.openInputStream(uri)).use(::readGpx)
    }) { sections ->
        if (sections.size == 1) previewImport(sections.single(), 1) else {
            val labels = sections.mapIndexed { index, points -> "第 ${index + 1} 段 · ${points.size} 点 · ${kilometers(points)}" }
            AlertDialog.Builder(activity).setTitle("选择要导入的 GPX 段")
                .setItems(labels.toTypedArray()) { _, index -> previewImport(sections[index], index + 1) }
                .setNegativeButton("取消", null).show()
        }
    }

    private fun previewImport(points: List<Point>, segment: Int) {
        AlertDialog.Builder(activity).setTitle("GPX 预览").setMessage("${points.size} 点 · ${kilometers(points)}")
            .setPositiveButton("继续设置") { _, _ ->
                val waypoints = if (points.size == 1) points else listOf(points.first(), points.last())
                edit(SavedRoute("GPX 第 $segment 段", waypoints.map { Waypoint(it) },
                    points.takeIf { it.size > 1 }.orEmpty(), imported = true))
            }.setNegativeButton("取消", null).show()
    }

    fun export(uri: Uri) {
        val id = exportId
        exportId = 0
        load("无法导出 GPX", {
            val route = requireNotNull(store.load(id))
            requireNotNull(activity.contentResolver.openOutputStream(uri, "wt")).use { writeGpx(route, it) }
        }) { notify("GPX 已导出") }
    }

    private fun column(padding: Int = 16) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val px = (padding * resources.displayMetrics.density).toInt()
        setPadding(px, 0, px, px)
    }

    private fun field(value: String, decimal: Boolean = false, integer: Boolean = false) = EditText(activity).apply {
        inputType = if (decimal || integer) InputType.TYPE_CLASS_NUMBER or
            (if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0) else InputType.TYPE_CLASS_TEXT
        setSingleLine()
        setText(value)
    }

    private fun text(value: String) = TextView(activity).apply { text = value; textSize = 14f }
    private fun kilometers(points: List<Point>) = String.format(Locale.ROOT, "%.2f 公里", Route(points).length / 1000)
    private fun duration(seconds: Long) = if (seconds < 60) "$seconds 秒" else "${seconds / 60} 分 ${seconds % 60} 秒"

    private fun <T> load(error: String, task: () -> T, failed: () -> Unit = {}, success: (T) -> Unit) {
        worker.execute {
            val result = runCatching(task)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                result.onSuccess(success).onFailure { failed(); notify(error) }
            }
        }
    }
}
