/*
 * Copyright (C) 2026 TingYuNya
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.local.tgphotosync.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewStub
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.AttrRes
import androidx.annotation.IdRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import com.local.tgphotosync.AdvancedToolsGate
import com.local.tgphotosync.LogMediaScope
import com.local.tgphotosync.R

internal enum class AppPage(
    @IdRes val root: Int,
    @IdRes val stubId: Int? = null,
    val tabIndex: Int? = null,
    val parent: AppPage? = null,
    @StringRes val titleRes: Int
) {
    HOME(R.id.homeScreen, tabIndex = 0, titleRes = R.string.tab_title_live),
    OVERVIEW(R.id.overviewScreen, tabIndex = 1, titleRes = R.string.tab_title_history),
    RECORDS(R.id.recordsScreen, tabIndex = 2, titleRes = R.string.tab_title_records),
    SETTINGS(R.id.settingsScreen, tabIndex = 3, titleRes = R.string.tab_title_settings),
    BOT_TOKEN(R.id.botTokenScreen, parent = SETTINGS, titleRes = R.string.nav_bot_token),
    ADVANCED(R.id.advancedSettingsScreen, stubId = R.id.stubAdvancedSettings, parent = SETTINGS, titleRes = R.string.nav_advanced_settings),
    PERMISSIONS(R.id.permissionsScreen, stubId = R.id.stubPermissions, parent = ADVANCED, titleRes = R.string.nav_permissions),
    GUIDES(R.id.guidesLandingScreen, stubId = R.id.stubGuidesLanding, parent = SETTINGS, titleRes = R.string.drawer_help),
    HELP(R.id.helpScreen, stubId = R.id.stubHelp, parent = GUIDES, titleRes = R.string.guide_user_name),
    DEV_GUIDE(R.id.developerGuideScreen, stubId = R.id.stubDeveloperGuide, parent = GUIDES, titleRes = R.string.guide_dev_name),
    DISCLAIMER(R.id.disclaimerScreen, stubId = R.id.stubDisclaimer, parent = SETTINGS, titleRes = R.string.disclaimer_page_title),
    ABOUT(R.id.aboutScreen, stubId = R.id.stubAbout, parent = SETTINGS, titleRes = R.string.about_page_title);

    val isRootTab: Boolean get() = tabIndex != null

    fun rootTabIndex(): Int = generateSequence(this) { it.parent }.last().tabIndex ?: 0
}

internal data class PageVisit(
    val page: AppPage,
    val failures: Boolean = false,
    val pending: Boolean = false,
    val logScope: LogMediaScope = LogMediaScope.REALTIME,
    val guideOrigin: AppPage? = null
) {
    fun save() = Bundle().apply {
        putString("selectedPage", page.name)
        putBoolean("failures", failures)
        putBoolean("pending", pending)
        putString("logScope", logScope.name)
        putString("tokenGuideOrigin", guideOrigin?.name)
    }

    companion object {
        fun restore(state: Bundle): PageVisit? {
            val page = AppPage.entries.firstOrNull { it.name == state.getString("selectedPage") } ?: return null
            return PageVisit(
                page,
                state.getBoolean("failures"),
                state.getBoolean("pending"),
                LogMediaScope.entries.firstOrNull { it.name == state.getString("logScope") } ?: LogMediaScope.REALTIME,
                AppPage.entries.firstOrNull { it.name == state.getString("tokenGuideOrigin") }
            )
        }
    }
}

internal class AppNavigator(
    private val activity: AppCompatActivity,
    private val canLeaveCurrentPage: () -> Boolean,
    private val onPageInflated: (page: AppPage, rootView: View) -> Unit,
    private val onPageRendered: (visit: PageVisit, previousPage: AppPage?, scanOverview: Boolean) -> Unit
) {
    private data class NavTabViews(
        val page: AppPage,
        val container: View,
        val icon: QNavIconView,
        val label: TextView
    )

    private val rootHeader = activity.findViewById<View>(R.id.rootTabHeader)
    private val subpageHeader = activity.findViewById<View>(R.id.subpageHeader)
    private val rootHeading = activity.findViewById<TextView>(R.id.tvHomeHeading)
    private val subpageTitle = activity.findViewById<TextView>(R.id.tvSubpageTitle)
    private val btnNavigateUp = activity.findViewById<View>(R.id.btnNavigateUp)
    private val navActivePill = activity.findViewById<View>(R.id.navActivePill)
    private val navDockItemsHost = activity.findViewById<View>(R.id.navDockItemsHost)

    private val tabs = listOf(
        NavTabViews(
            AppPage.HOME,
            activity.findViewById(R.id.navTabLive),
            activity.findViewById(R.id.navIconLive),
            activity.findViewById(R.id.navLabelLive)
        ),
        NavTabViews(
            AppPage.OVERVIEW,
            activity.findViewById(R.id.navTabHistory),
            activity.findViewById(R.id.navIconHistory),
            activity.findViewById(R.id.navLabelHistory)
        ),
        NavTabViews(
            AppPage.RECORDS,
            activity.findViewById(R.id.navTabRecords),
            activity.findViewById(R.id.navIconRecords),
            activity.findViewById(R.id.navLabelRecords)
        ),
        NavTabViews(
            AppPage.SETTINGS,
            activity.findViewById(R.id.navTabSettings),
            activity.findViewById(R.id.navIconSettings),
            activity.findViewById(R.id.navLabelSettings)
        )
    )

    private val activeColor = resolveThemeColor(activity, R.attr.tgSkyInk, R.color.app_sky_ink)
    private val mutedColor = ContextCompat.getColor(activity, R.color.app_muted)
    private val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val regularTypeface = Typeface.create("sans-serif", Typeface.NORMAL)

    private val inflatedViews = HashMap<AppPage, View>(AppPage.entries.size)

    var currentVisit: PageVisit = PageVisit(AppPage.HOME)
        private set
    val currentPage: AppPage get() = currentVisit.page
    val previousPages = ArrayDeque<PageVisit>()
    var tokenGuideOrigin: AppPage? = null
        private set
    private var pageInitialized = false
    private var pillPositioned = false

    val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            navigateUp()
        }
    }

    init {
        activity.onBackPressedDispatcher.addCallback(activity, backCallback)
        btnNavigateUp.setOnClickListener { activity.onBackPressedDispatcher.onBackPressed() }
        for (page in AppPage.entries) {
            if (page.stubId == null) {
                activity.findViewById<View>(page.root)?.let { inflatedViews[page] = it }
            }
        }
        for (tab in tabs) {
            attachJellyPress(tab.container)
            tab.container.setOnClickListener {
                if (!canLeaveCurrentPage()) return@setOnClickListener
                if (currentPage != tab.page) {
                    selectTab(tab.page)
                } else {
                    tab.icon.triggerBounce()
                }
            }
        }
        navDockItemsHost.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                moveActivePill(currentPage.rootTabIndex(), animate = false)
            }
        }
    }

    private fun ensureInflated(page: AppPage): View {
        inflatedViews[page]?.let { return it }
        activity.findViewById<View>(page.root)?.let { existing ->
            inflatedViews[page] = existing
            return existing
        }
        val stubId = requireNotNull(page.stubId) { "Page $page has no ViewStub and is missing from layout" }
        val stub = requireNotNull(activity.findViewById<ViewStub>(stubId)) { "Missing ViewStub for $page" }
        val inflated = stub.inflate()
        inflatedViews[page] = inflated
        onPageInflated(page, inflated)
        return inflated
    }

    private fun attachJellyPress(target: View) {
        target.setOnTouchListener { view, event ->
            if (ValueAnimator.areAnimatorsEnabled()) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        view.animate().cancel()
                        view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L)
                            .setInterpolator(DecelerateInterpolator()).start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.animate().cancel()
                        view.animate().scaleX(1f).scaleY(1f).setDuration(260L)
                            .setInterpolator(OvershootInterpolator(1.5f)).start()
                    }
                }
            }
            false
        }
    }

    fun restore(savedInstanceState: Bundle?) {
        savedInstanceState?.getBundle("previousPages")?.let { history ->
            repeat(history.size()) { index ->
                history.getBundle(index.toString())?.let(PageVisit::restore)?.let(previousPages::addLast)
            }
        }
        val visit = savedInstanceState?.getBundle("currentVisit")?.let(PageVisit::restore)
            ?: savedInstanceState?.let(PageVisit::restore) ?: PageVisit(AppPage.HOME)
        renderPage(visit, scanOverview = false)
    }

    fun saveState(outState: Bundle) {
        outState.putBundle("currentVisit", currentVisit.save())
        outState.putBundle("previousPages", Bundle().apply {
            previousPages.forEachIndexed { index, visit -> putBundle(index.toString(), visit.save()) }
        })
    }

    fun selectTab(page: AppPage, scanOverview: Boolean = true) {
        require(page.isRootTab)
        if (page == AppPage.HOME) {
            previousPages.clear()
        } else if (currentPage != page) {
            previousPages.clear()
            previousPages.addLast(PageVisit(AppPage.HOME))
        }
        val scope = if (page == AppPage.RECORDS) LogMediaScope.REALTIME else currentVisit.logScope
        renderPage(PageVisit(page, logScope = scope), scanOverview)
    }

    fun showPage(
        page: AppPage,
        failures: Boolean = false,
        scanOverview: Boolean = true,
        pending: Boolean = false,
        logScope: LogMediaScope = LogMediaScope.REALTIME,
        guideOrigin: AppPage? = null
    ) {
        if (page != currentPage) previousPages.addLast(currentVisit)
        renderPage(PageVisit(page, failures, pending, logScope, guideOrigin), scanOverview)
    }

    fun navigateUp() {
        val previous = previousPages.removeLastOrNull()
            ?: PageVisit(tokenGuideOrigin ?: currentPage.parent ?: AppPage.HOME)
        renderPage(previous, scanOverview = false)
    }

    fun goHome() {
        previousPages.clear()
        renderPage(PageVisit(AppPage.HOME), scanOverview = false)
    }

    fun removeAdvancedFromStack() {
        previousPages.removeAll { it.page == AppPage.ADVANCED || it.page == AppPage.PERMISSIONS }
    }

    fun renderPage(visit: PageVisit, scanOverview: Boolean) {
        val page = visit.page
        if ((page == AppPage.ADVANCED || page == AppPage.PERMISSIONS) && !AdvancedToolsGate.enabled) {
            removeAdvancedFromStack()
            if (previousPages.lastOrNull()?.page == AppPage.SETTINGS) previousPages.removeLast()
            renderPage(PageVisit(AppPage.SETTINGS), scanOverview = false)
            return
        }
        val previousPage = if (pageInitialized) currentPage else null
        tokenGuideOrigin = visit.guideOrigin.takeIf { page == AppPage.HELP }
        val animateSwitch = pageInitialized && page != currentPage
        val tabChanged = previousPage != null && previousPage.rootTabIndex() != page.rootTabIndex()
        pageInitialized = true

        val targetView = ensureInflated(page)
        for ((target, view) in inflatedViews) {
            val show = target == page
            view.animate().cancel()
            view.isVisible = show
            if (show && animateSwitch && ValueAnimator.areAnimatorsEnabled()) {
                view.alpha = 0f
                view.translationY = 6f * activity.resources.displayMetrics.density
                view.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(220L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else {
                view.alpha = 1f
                view.translationY = 0f
            }
        }
        targetView.isVisible = true

        currentVisit = visit

        val isRoot = page.isRootTab
        rootHeader.isVisible = isRoot
        subpageHeader.isVisible = !isRoot
        if (isRoot) {
            rootHeading.setText(page.titleRes)
        } else {
            subpageTitle.setText(page.titleRes)
        }

        val activeTabIdx = page.rootTabIndex()
        for (tab in tabs) {
            val selected = tab.page.tabIndex == activeTabIdx
            tab.container.isSelected = selected
            tab.icon.setActive(selected, animateBounce = selected && (animateSwitch || tabChanged))
            val tint = if (selected) activeColor else mutedColor
            tab.label.setTextColor(tint)
            tab.label.typeface = if (selected) mediumTypeface else regularTypeface
        }
        moveActivePill(activeTabIdx, animate = pillPositioned && animateSwitch)

        backCallback.isEnabled = page != AppPage.HOME || previousPages.isNotEmpty()
        onPageRendered(visit, previousPage, scanOverview)
    }

    private fun moveActivePill(tabIdx: Int, animate: Boolean) {
        val target = tabs.getOrNull(tabIdx)?.container ?: return
        val apply = {
            val targetW = target.width
            val targetH = target.height
            if (targetW > 0 && targetH > 0) {
                val lp = navActivePill.layoutParams
                if (lp.width != targetW || lp.height != targetH) {
                    lp.width = targetW
                    lp.height = targetH
                    navActivePill.layoutParams = lp
                }
                val destX = target.left.toFloat()
                val destY = target.top.toFloat()
                navActivePill.animate().cancel()
                if (animate && ValueAnimator.areAnimatorsEnabled()) {
                    navActivePill.animate()
                        .translationX(destX)
                        .translationY(destY)
                        .setDuration(320L)
                        .setInterpolator(OvershootInterpolator(1.05f))
                        .start()
                } else {
                    navActivePill.translationX = destX
                    navActivePill.translationY = destY
                }
                pillPositioned = true
            }
        }
        if (target.isLaidOut && target.width > 0 && target.height > 0) apply()
        else target.doOnLayout { apply() }
    }

    private fun resolveThemeColor(context: Context, @AttrRes attr: Int, fallbackRes: Int): Int {
        val out = TypedValue()
        return if (context.theme.resolveAttribute(attr, out, true)) {
            if (out.resourceId != 0) ContextCompat.getColor(context, out.resourceId) else out.data
        } else {
            ContextCompat.getColor(context, fallbackRes)
        }
    }
}
