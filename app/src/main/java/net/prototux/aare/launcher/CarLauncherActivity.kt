package net.prototux.aare.launcher

import android.app.Activity
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import net.prototux.aare.car.CarState
import java.lang.ref.WeakReference

/**
 * The car launcher: a grid of the apps chosen for the car, shown on the hidden car display only.
 * A tap opens the app there. The home button and the call screen are [CarOverlay]'s.
 */
class CarLauncherActivity : Activity() {
    private var apps: List<ResolveInfo> = emptyList()
    private lateinit var grid: GridView
    private lateinit var empty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        // before any content, so TCL's MenuBar is never added
        net.prototux.aare.TclMenuBar.beforeContent(this)
        super.onCreate(savedInstanceState)
        // Only on the car: opened on the phone's own screen by mistake, it closes.
        if (display?.displayId == android.view.Display.DEFAULT_DISPLAY) { finish(); return }
        instances += WeakReference(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 18, 22))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        root.addView(TextView(this).apply {
            text = CarState.headUnit.ifBlank { getString(net.prototux.aare.R.string.app_name) }
            setTextColor(Color.rgb(170, 176, 186))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(4), 0, 0, dp(8))
        })
        empty = TextView(this).apply {
            text = "No apps chosen for the car.\nChoose them in Settings > Car apps."
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(empty, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        grid = GridView(this).apply {
            columnWidth = dp(112)
            numColumns = GridView.AUTO_FIT
            stretchMode = GridView.STRETCH_SPACING_UNIFORM
            verticalSpacing = dp(12)
            isFocusable = true
            setOnItemClickListener { _, _, pos, _ -> apps.getOrNull(pos)?.let { open(it.activityInfo.packageName) } }
        }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        display?.displayId?.let { CarOverlay.onDisplay(it)?.setHomeVisible(false) }
        // No reload here: onCreate loads the apps, and refreshAll() reloads them when the choice changes.
    }

    override fun onPause() {
        super.onPause()
        display?.displayId?.let { CarOverlay.onDisplay(it)?.setHomeVisible(true) }
    }

    override fun onDestroy() {
        instances.removeAll { it.get() == null || it.get() === this }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = Unit // home stays home

    private fun open(pkg: String) {
        val displayId = display?.displayId ?: return
        net.prototux.aare.car.CarSession.current?.open(pkg, displayId)
    }

    fun refresh() {
        if (isFinishing || isDestroyed || !::grid.isInitialized) return
        val selectedPackage = apps.getOrNull(grid.selectedItemPosition)?.activityInfo?.packageName
        apps = CarApps.shown(this)
        empty.visibility = if (apps.isEmpty()) View.VISIBLE else View.GONE
        grid.visibility = if (apps.isEmpty()) View.GONE else View.VISIBLE
        grid.adapter = Adapter()
        val position = apps.indexOfFirst { it.activityInfo.packageName == selectedPackage }
        if (position >= 0) grid.setSelection(position)
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = apps.size
        override fun getItem(position: Int) = apps[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val r = apps[position]
            val cell = (convertView as? LinearLayout) ?: LinearLayout(this@CarLauncherActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(8), dp(4), dp(8))
                addView(ImageView(context), LinearLayout.LayoutParams(dp(64), dp(64)))
                addView(TextView(context).apply {
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = Gravity.CENTER
                    maxLines = 2
                })
            }
            (cell.getChildAt(0) as ImageView).setImageDrawable(r.loadIcon(packageManager))
            (cell.getChildAt(1) as TextView).text = r.loadLabel(packageManager)
            return cell
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private val instances = java.util.concurrent.CopyOnWriteArrayList<WeakReference<CarLauncherActivity>>()

        /** The chosen apps changed: show them now. */
        fun refreshAll() = instances.forEach { ref -> ref.get()?.let { a -> a.runOnUiThread { if (!a.isFinishing) a.refresh() } } }

        /** The car is gone. */
        fun finishOnDisplay(displayId: Int) = instances.forEach { ref ->
            ref.get()?.let { a ->
                a.runOnUiThread { if (a.display?.displayId == displayId) a.finish() }
            }
        }
    }
}
