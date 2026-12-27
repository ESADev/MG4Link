package com.andrerinas.openheadunit.main

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** #86: the extra map's size in dpi, in the Google Maps tab with the advanced options on. */
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w1920dp-h720dp-land-night-mdpi")
class ExtraMapSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun all(view: View, out: MutableList<View> = mutableListOf()): List<View> {
        out.add(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) all(view.getChildAt(i), out)
        return out
    }

    private var controller: org.robolectric.android.controller.ActivityController<DaSettingsActivity>? = null

    /** A screen left open would be recreated by the next test's theme signal, and fail it. */
    @org.junit.After fun close() {
        controller?.pause()?.stop()?.destroy()
        controller = null
    }

    /** Opens [tab] with its advanced options on, after [prepare] set the settings. */
    private fun openTab(tab: Int, prepare: (Settings) -> Unit): DaSettingsActivity {
        // No phone session left over from another test: the settings shown are the car's.
        com.andrerinas.openheadunit.utils.PhoneProfiles.sessionEnded(app)
        app.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("phone_profiles", Context.MODE_PRIVATE).edit().clear().commit()
        prepare(Settings(app))
        val activity = Robolectric.buildActivity(DaSettingsActivity::class.java, DaSettingsActivity.intent(app, tab))
            .setup().also { controller = it }.get()
        shadowOf(Looper.getMainLooper()).idle()
        // The switch under the tabs shows the advanced options on every page.
        activity.findViewById<View>(R.id.settings_advanced).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    /** The Navigation tab with its advanced options open, after [prepare] set the settings. */
    private fun mapsTab(prepare: (Settings) -> Unit): DaSettingsActivity =
        openTab(DaSettingsActivity.TAB_NAVIGATION, prepare)

    /** The value shown by the row titled [title], or null when the row is not shown. */
    private fun value(activity: DaSettingsActivity, title: Int): TextView? {
        val text = activity.getString(title)
        val titleView = all(activity.window.decorView).filterIsInstance<TextView>()
            .firstOrNull { it.id == R.id.row_title && it.text.toString() == text } ?: return null
        var row: View = titleView
        while (row.findViewById<View>(R.id.row_control) == null) row = row.parent as View
        return all(row.findViewById(R.id.row_control)).filterIsInstance<TextView>().first()
    }

    /** The list a value row opened, by its items' text, and a click on the item [pick]. */
    private fun pickFromList(pick: String? = null): List<String> {
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        val rows = all(dialog.window!!.decorView).filterIsInstance<android.widget.RadioButton>()
        val items = rows.map { it.text.toString() }
        if (pick != null) {
            rows[items.indexOf(pick)].performClick()
            shadowOf(Looper.getMainLooper()).idle()
        }
        return items
    }

    @Test fun `the cluster map's size is in dpi, 100 by default`() {
        val activity = mapsTab { it.extraMap = true; it.mapTarget = Settings.MAP_TARGET_CLUSTER }
        val size = value(activity, R.string.dset_cluster_map_size)!!
        assertEquals("100 dpi  ›", size.text.toString())
        size.performClick()
        assertEquals(listOf("80 dpi", "100 dpi", "110 dpi", "120 dpi (standard)", "140 dpi", "160 dpi (standard)", "200 dpi", "240 dpi"),
            pickFromList())
    }

    @Test fun `a density picked for the cluster is kept for the cluster only`() {
        val activity = mapsTab { it.extraMap = true; it.mapTarget = Settings.MAP_TARGET_CLUSTER }
        value(activity, R.string.dset_cluster_map_size)!!.performClick()
        pickFromList("120 dpi (standard)")
        assertEquals(120, Settings(app).clusterMapDpi)
        assertEquals(160, Settings(app).tileMapDpi)
        assertEquals("120 dpi  ›", value(activity, R.string.dset_cluster_map_size)!!.text.toString())
    }

    @Test fun `in an app's tile the size starts at 160 dpi`() {
        val activity = mapsTab { it.extraMap = true; it.mapTarget = Settings.MAP_TARGET_DASH }
        assertEquals("160 dpi  ›", value(activity, R.string.dset_cluster_map_size)!!.text.toString())
    }

    @Test fun `without the extra map, its size row does not show`() {
        val activity = mapsTab { it.extraMap = false }
        assertNull(value(activity, R.string.dset_cluster_map_size))
    }

    @Test fun `with settings for each phone, the page shows and changes the chosen phone's own`() {
        val activity = mapsTab {
            it.extraMap = true
            it.mapTarget = Settings.MAP_TARGET_CLUSTER
            it.phoneProfiles = true
        }
        // No phone has connected yet: the other phones' settings.
        assertEquals(activity.getString(R.string.dset_other_phones) + "  ›",
            value(activity, R.string.dset_settings_of)!!.text.toString())
        value(activity, R.string.dset_cluster_map_size)!!.performClick()
        pickFromList("140 dpi")
        // Not the car's live settings: the other phones' own.
        assertEquals(100, Settings(app).clusterMapDpi)
        assertEquals(140, com.andrerinas.openheadunit.utils.PhoneProfiles
            .settingsOf(app, com.andrerinas.openheadunit.utils.PhoneProfiles.OTHERS).clusterMapDpi)
        assertEquals("140 dpi  ›", value(activity, R.string.dset_cluster_map_size)!!.text.toString())
    }
    private fun rowTitles(activity: DaSettingsActivity): List<String> =
        all(activity.findViewById(R.id.settings_list)).filterIsInstance<TextView>()
            .filter { it.id == R.id.row_title }.map { it.text.toString() }

    @Test fun `all seven tabs and the advanced switch fit inside 720px without overlap`() {
        val activity = openTab(DaSettingsActivity.TAB_MAPS) {}
        val root = activity.window.decorView
        repeat(2) {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 1920, 720)
            shadowOf(Looper.getMainLooper()).idle()
        }
        val tabBox = activity.findViewById<ViewGroup>(R.id.settings_tabs)
        val advanced = activity.findViewById<View>(R.id.settings_advanced)
        assertEquals(7, tabBox.childCount)
        val tabBoxLoc = IntArray(2).also { tabBox.getLocationInWindow(it) }
        val advLoc = IntArray(2).also { advanced.getLocationInWindow(it) }
        var prevBottom = -1
        for (i in 0 until tabBox.childCount) {
            val child = tabBox.getChildAt(i)
            val top = tabBoxLoc[1] + child.top
            val bottom = tabBoxLoc[1] + child.bottom
            org.junit.Assert.assertTrue("tab $i clipped top=$top", top >= 0)
            org.junit.Assert.assertTrue("tab $i overlaps previous ($top < $prevBottom)", top >= prevBottom)
            org.junit.Assert.assertTrue("tab $i bottom=$bottom > 720", bottom <= 720)
            prevBottom = bottom
        }
        org.junit.Assert.assertTrue("tabs bottom=$prevBottom overlaps advanced top=${advLoc[1]}", prevBottom <= advLoc[1])
        org.junit.Assert.assertTrue("advanced bottom=${advLoc[1] + advanced.height} > 720", advLoc[1] + advanced.height <= 720)
    }

    @Test fun `Google Maps and Navigation tabs cleanly separate EV settings from displays and other-app learning`() {
        val mapsActivity = openTab(DaSettingsActivity.TAB_MAPS) {
            it.batteryForGoogleMaps = true
            it.extraMap = true
            it.mapTarget = Settings.MAP_TARGET_CLUSTER
        }
        val mapsTitles = rowTitles(mapsActivity)
        org.junit.Assert.assertTrue(mapsActivity.getString(R.string.dset_maps_range) in mapsTitles)
        org.junit.Assert.assertTrue(mapsActivity.getString(R.string.dset_min_charger_arrival) in mapsTitles)
        org.junit.Assert.assertTrue(mapsActivity.getString(R.string.dset_destination_arrival) in mapsTitles)
        org.junit.Assert.assertTrue(mapsActivity.getString(R.string.trip_option) in mapsTitles)
        org.junit.Assert.assertTrue(mapsActivity.getString(R.string.learn_option) in mapsTitles)
        org.junit.Assert.assertFalse(mapsActivity.getString(R.string.dset_extra_map) in mapsTitles)
        org.junit.Assert.assertFalse(mapsActivity.getString(R.string.dset_cluster_map_size) in mapsTitles)
        org.junit.Assert.assertFalse(mapsActivity.getString(R.string.dset_cluster_guidance) in mapsTitles)
        org.junit.Assert.assertFalse(mapsActivity.getString(R.string.learn_other_option) in mapsTitles)
        controller?.pause()?.stop()?.destroy()
        controller = null

        val navActivity = openTab(DaSettingsActivity.TAB_NAVIGATION) {
            it.batteryForGoogleMaps = true
            it.extraMap = true
            it.mapTarget = Settings.MAP_TARGET_CLUSTER
        }
        val navTitles = rowTitles(navActivity)
        org.junit.Assert.assertTrue(navActivity.getString(R.string.dset_extra_map) in navTitles)
        org.junit.Assert.assertTrue(navActivity.getString(R.string.dset_cluster_map_size) in navTitles)
        org.junit.Assert.assertTrue(navActivity.getString(R.string.dset_cluster_guidance) in navTitles)
        org.junit.Assert.assertTrue(navActivity.getString(R.string.learn_other_option) in navTitles)
        org.junit.Assert.assertFalse(navActivity.getString(R.string.dset_maps_range) in navTitles)
        org.junit.Assert.assertFalse(navActivity.getString(R.string.dset_min_charger_arrival) in navTitles)
        org.junit.Assert.assertFalse(navActivity.getString(R.string.dset_destination_arrival) in navTitles)
        org.junit.Assert.assertFalse(navActivity.getString(R.string.trip_option) in navTitles)
        org.junit.Assert.assertFalse(navActivity.getString(R.string.dset_preheat) in navTitles)
        org.junit.Assert.assertFalse(navActivity.getString(R.string.learn_option) in navTitles)
    }
}
