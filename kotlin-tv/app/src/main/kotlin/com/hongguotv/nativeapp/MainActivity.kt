// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.widget.*
import android.text.TextUtils
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import java.util.concurrent.Executors

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity: Activity() {
    private val bg=TvStyle.background; private val surface=TvStyle.surface
    private val accent=TvStyle.accent; private val white=TvStyle.text; private val muted=TvStyle.muted
    private val main=Handler(Looper.getMainLooper())
    private val io=Executors.newFixedThreadPool(3)
    private val repository=ContentRepository()
    private val networkCleanup=Executors.newSingleThreadExecutor()
    private val prefetchWorker=Executors.newSingleThreadExecutor()
    private var prefetchHttp: okhttp3.OkHttpClient?=null
    private var playbackHttp: okhttp3.OkHttpClient?=null
    private var queuedHttp: okhttp3.OkHttpClient?=null
    private var queuedVideo: RemoteVideo?=null
    private var queuedEpisodeId=""
    private val preparedNext=PreparedSlot<RemoteVideo>({ android.os.SystemClock.elapsedRealtime() })
    private val deviceRegisterLock = Any()
    @Volatile private var deviceRegistering = false

    private fun ensureDeviceRegistered() {
        if(library.deviceRegistered() || deviceRegistering) return
        deviceRegistering = true
        io.submit {
            val registered = registerDeviceOnce()
            main.post {
                deviceRegistering = false
                if(registered && foreground && screen == "catalog" && tab == 0) showCatalog(load = true)
            }
        }
    }

    private fun registerDeviceOnce(force: Boolean = false): Boolean {
        synchronized(deviceRegisterLock) {
            if(!force && library.deviceRegistered()) {
                if (repository.deviceIdentity.isEmpty()) {
                    repository.deviceIdentity = library.deviceIdentity()
                }
                if (repository.registrationCookies.isEmpty()) {
                    repository.registrationCookies = library.deviceCookies()
                }
                return true
            }
            val registered = runCatching { repository.registerDevice() }.getOrNull() ?: return false
            library.saveDeviceIdentity(registered.deviceId, registered.installId, registered.cookies)
            repository.deviceIdentity = library.deviceIdentity()
            repository.registrationCookies = library.deviceCookies()
            return true
        }
    }
    private var prefetchJob: java.util.concurrent.Future<*>?=null
    private var prefetchScope: RequestScope?=null
    private var prefetchedFor=""
    private var readySince=0L
    private lateinit var artwork: ArtworkLoader
    private data class DeferredUi(val apply: ()->Unit,val discard: ()->Unit={})
    private var deferredWork: DeferredUi?=null
    private var initialCatalogPending=true
    private var restoreStoppedPage=false
    private var pendingDetail: Series?=null
    private var detailAutoplay=true
    private var libraryLoadError: Throwable?=null
    private var workScope: RequestScope?=null
    private var workJob: java.util.concurrent.Future<*>?=null
    private var playerListener: Player.Listener?=null
    private lateinit var playbackTitle: TextView
    private var directPlayback=false
    private var detailSeasons: List<Series> = emptyList()
    private val seasonsWorker=Executors.newSingleThreadExecutor()
    private var seasonsJob: java.util.concurrent.Future<*>?=null
    private var seasonsRequestId=0L
    private var userSeeking=false
    private var touchDragging=false
    private var touchMode=0 // 0=none, 1=seek, 2=volume, 3=brightness
    private var touchPointerId=MotionEvent.INVALID_POINTER_ID
    private var touchDragStartX=0f
    private var touchDragStartY=0f
    private var touchDragStartPos=0L
    private var touchDragTarget=-1L
    private var touchStartVolume=0
    private var touchStartBrightness=0.5f
    private var playerSeasonButton: TextView?=null
    private var detailSeasonContainer: LinearLayout?=null
    private var collection: String?=null
    private var collectionReturn: CatalogState?=null
    private var collectionFocus=""
    private var collectionBack: View?=null
    private val pageSize=20
    private var catalogScroll: ScrollView?=null
    private var catalogBody: LinearLayout?=null
    private var homePosition: HomeScreen.Position?=null
    private var catalogPageKey=""
    private val scrollPositions=mutableMapOf<String,Int>()
    private val catalogCards=linkedMapOf<String,View>()
    private val cardImages=linkedMapOf<String,Pair<ImageView,String>>()
    private var prefetchAttemptAt=0L
    private var prefetchAttempts=0
    private var homeScreen: HomeScreen?=null
    private var selectionPreview: SeriesPreview?=null
    private var homeFromCache=false
    private var homeUpdateCount=0
    private var launchStarted=android.os.SystemClock.elapsedRealtime()
    private val activityStarted=launchStarted
    private var homeContentLogged=false
    private lateinit var library: Library
    private lateinit var tvTools: TvTools
    private lateinit var updater: AppUpdater
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer=SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped=false
    private var playerView: PlayerView?=null
    private var danmakuOverlay: DanmakuOverlayView?=null
    private var danmakuJob: java.util.concurrent.Future<*>?=null
    private var danmakuRequestId=0L
    private var danmakuScope: RequestScope?=null
    private val danmakuWorker=Executors.newSingleThreadExecutor()
    private val danmakuTick=object: Runnable {
        override fun run() {
            if(!foreground || isDestroyed || screen!="player") return
            val overlay=danmakuOverlay
            val p=player
            if(overlay!=null && library.danmakuEnabled && p!=null && playbackReady && !playError) {
                overlay.syncPlayback(pendingSeek ?: p.currentPosition, p.isPlaying)
            }
            main.postDelayed(this, 80)
        }
    }
    private lateinit var favoriteMonitor: FavoriteMonitor
    private val favoriteBadges=mutableMapOf<String,TextView>()
    private var favoriteStatus: TextView?=null
    private var favoriteCheck: TextView?=null
    private var homeUpdates: TextView?=null
    private val resumeCards=mutableListOf<View>()
    private var episodePanel: EpisodePanel?=null
    private val recovery=RecoveryBudget()
    private var retryPending=false
    private var autoRecovery=false
    private var startPosition=0L
    private var retryPosition=0L
    private var requestedAutoplay=true
    private var retryAutoplay=true
    private var foreground=false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered=false
    private val networkCallback=object: ConnectivityManager.NetworkCallback() {
        private fun changed() { main.post { if(connectivity.isActiveNetworkMetered || !networkAvailable()) cancelPrefetch(); if(foreground && screen=="player" && playError && autoRecovery) scheduleRecovery() } }
        override fun onAvailable(network: Network) { changed() }
        override fun onLost(network: Network) { changed() }
        override fun onCapabilitiesChanged(network: Network,capabilities: NetworkCapabilities) { changed() }
        override fun onBlockedStatusChanged(network: Network,blocked: Boolean) { changed() }
    }
    private val retryRunnable=Runnable {
        retryPending=false
        if(foreground && screen=="player" && playError && autoRecovery) {
            if(!networkAvailable()) scheduleRecovery()
            else if(recovery.consume()) {
                android.util.Log.i("HongguoTV","Automatic playback recovery ${recovery.attempts}/3 at ${retryPosition}ms")
                playEpisode(episodeIndex,retryPosition,retryAutoplay,recovering=true)
            }
        }
    }
    private lateinit var root: FrameLayout
    private var generation=0
    private var screen="catalog"
    private var tab=0
    private var page=1
    private var query=""
    private var catalog=emptyList<Series>()
    private var hasMore=false
    private var catalogFocus=""
    private data class CatalogState(val page: Int,val items: List<Series>,val hasMore: Boolean,val ranking: ComicRanking?)
    private var ranking: ComicRanking?=null
    private var selectedRankBoard: RankBoard=RankBoard.HOT_DRAMA
    private val rankBoardButtons=linkedMapOf<RankBoard,TextView>()
    private var rankRefresh: View?=null
    private var rankSubtitle: TextView?=null
    private var settingsUpdateButton: TextView?=null
    private val tabState=mutableMapOf<Int,CatalogState>()
    private val tabFocus=mutableMapOf<Int,String>()
    private val nav=mutableListOf<View>()
    private val typeButtons=mutableMapOf<ContentType,View>()
    private var sourceButton: TextView?=null
    private var selectedGenreId=""
    private var availableGenres: List<GenreFilter> = emptyList()
    private val genreButtons=mutableMapOf<String,View>()
    private var searchInput: View?=null
    private var searchButton: View?=null
    private val searchActions=mutableListOf<View>()
    private var historyManage: View?=null
    private var detail: Detail?=null
    private var episodeIndex=0
    private var group=0
    private var synopsisExpanded=false
    private var player: ExoPlayer?=null
    private var video: RemoteVideo?=null
    private var playbackReady=false
    private var pausedForLifecycle=false
    private lateinit var hud: LinearLayout
    private lateinit var playbackText: TextView
    private lateinit var progressBar: SeekBar
    private lateinit var controls: LinearLayout
    private var panel=false
    private var transportPlay: TextView?=null
    private var sleepButton: TextView?=null
    private var speedDialog: AlertDialog?=null
    private var pendingSeek: Long?=null
    private var playError=false
    private var lastSaved=0L
    private var quality=""
    private val tick=object: Runnable {
        override fun run() {
            if(!foreground || isDestroyed) return
            if(screen=="player") {
                if(sleepTimer.poll()) stopForSleep()
                if(hud.visibility==View.VISIBLE) updatePlaybackText()
                maybePrefetch()
                val now=android.os.SystemClock.elapsedRealtime()
                if(player?.isPlaying==true && now-lastSaved>5000) { saveProgress(); lastSaved=now }
            }
            main.postDelayed(this,1000)
        }
    }
    private val hideHud=Runnable { if(screen=="player" && !playError && !userSeeking && !touchDragging && episodePanel==null && !tvTools.showing && speedDialog==null && player?.isPlaying==true) hidePlaybackOverlay() }
    private val seekRunnable=Runnable { pendingSeek?.let { player?.seekTo(it) }; pendingSeek=null }
    private fun dp(value: Number)=(value.toFloat()*resources.displayMetrics.density).toInt()
    private fun widthDp()=resources.displayMetrics.widthPixels/resources.displayMetrics.density
    private fun lp(w: Int=LinearLayout.LayoutParams.MATCH_PARENT,h: Int=LinearLayout.LayoutParams.WRAP_CONTENT)=LinearLayout.LayoutParams(w,h)
    private fun rounded(color: Int,border: Int=Color.TRANSPARENT)=TvStyle.shape(this,color,border)
    private fun text(value: String,size: Float=16f,color: Int=white)=TextView(this).apply { text=value; textSize=size; setTextColor(color); includeFontPadding=false }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun row()=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
    private fun focusStyle(view: View,selected: Boolean=false) {
        view.id=View.generateViewId(); view.isFocusable=true; view.isFocusableInTouchMode=true
        fun paint(focused: Boolean) { view.background=rounded(if(focused) TvStyle.raised else if(selected) Color.rgb(61,39,34) else surface,if(focused) accent else Color.TRANSPARENT) }
        paint(false); view.setOnFocusChangeListener { _,focused -> paint(focused) }
    }
    private fun button(label: String,selected: Boolean=false,onClick: ()->Unit): TextView = text(label,15f).apply {
        gravity=Gravity.CENTER; setPadding(dp(14),dp(10),dp(14),dp(10)); minHeight=dp(42); focusStyle(this,selected); setOnClickListener { onClick() }
    }
    private fun addButton(parent: LinearLayout,label: String,selected: Boolean=false,onClick: ()->Unit): TextView {
        val view=button(label,selected,onClick); parent.addView(view,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT; rightMargin=dp(8) }); return view
    }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        library=Library(this); artwork=ArtworkLoader(this); tvTools=TvTools(this); root=FrameLayout(this).apply { setBackgroundColor(bg) }; setContentView(root)
        updater=AppUpdater(this, { foreground && library.isLoaded && screen=="catalog" && !tvTools.showing }, { refreshUpdateLabels() })
        connectivity=getSystemService(ConnectivityManager::class.java)
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback); networkRegistered=true }
        favoriteMonitor=FavoriteMonitor(library,repository) { refreshFavoriteLabels() }
        mediaSession=TvMediaSession(this,{ if(foreground && screen=="player") requestPlayback(true) },{ if(foreground && screen=="player") requestPlayback(false) },{ position -> if(foreground && screen=="player") seekTo(position) },{ direction -> skipEpisode(direction) },{ if(foreground && screen=="player") returnToDetail() })
        message(base(),"正在读取本机记录…")
        loadLibrary()
    }
    private fun showLibraryError(problem: Throwable) {
        val body=base(); error(body,problem) { message(base(),"正在读取本机记录…"); loadLibrary() }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }
    private fun handleIntent(intent: Intent?) {
        val searchQuery = intent?.getStringExtra("search")?.trim().orEmpty()
        if (searchQuery.isNotEmpty() && library.isLoaded) {
            val typeStr = intent?.getStringExtra("type")?.lowercase()
            val targetType = if (typeStr == "comic") ContentType.COMIC else ContentType.SHORT
            runSearch(searchQuery, targetType)
        }
    }
    private fun loadLibrary() {
        libraryLoadError=null
        library.loadAsync(onFailure={ problem ->
            if(!isDestroyed) { libraryLoadError=problem; if(foreground) showLibraryError(problem) }
        }) {
            repository.deviceIdentity=library.deviceIdentity()
            repository.registrationCookies=library.deviceCookies()
            repository.onDeviceRegistered = { registered ->
                library.saveDeviceIdentity(registered.deviceId, registered.installId, registered.cookies)
            }
            ensureDeviceRegistered()
            if(!isDestroyed && foreground) {
                showCatalog(load=true)
                favoriteMonitor.check()
                handleIntent(intent)
            }
        }
    }
    private fun base(title: String?=null): LinearLayout {
        root.removeAllViews(); root.setBackgroundColor(bg)
        val container=column(); val horizontal=dp(widthDp()*.05f); val vertical=(resources.displayMetrics.heightPixels*.05f).toInt()
        container.setPadding(horizontal,vertical,horizontal,vertical); root.addView(container,FrameLayout.LayoutParams(-1,-1))
        if(title!=null) { val heading=row(); addButton(heading,"‹ 返回") { goBack() }; heading.addView(text(title,22f).apply { setTypeface(null,Typeface.BOLD) },lp(0,dp(44)).apply { weight=1f }); container.addView(heading) }
        return container
    }
    private fun loadCover(view: ImageView,url: String) {
        var ancestor: View?=view
        var focused=false
        while(ancestor!=null && ancestor!==root) {
            if(ancestor.isFocused) { focused=true; break }
            ancestor=ancestor.parent as? View
        }
        artwork.load(view,url,if(focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE)
    }
    private fun cancelWork() {
        deferredWork?.discard?.invoke(); deferredWork=null
        workScope?.cancel(); workScope=null
        workJob?.cancel(true); workJob=null
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }
    private fun invalidatePage() {
        generation++; cancelWork(); artwork.cancelPage()
    }
    private fun releaseCatalogViews() {
        homeScreen?.let { homePosition=it.capturePosition() }
        catalogScroll?.let { scrollPositions[catalogPageKey]=it.scrollY }
        catalogBody=null
        homeScreen=null; selectionPreview=null; catalogScroll=null
        nav.clear(); typeButtons.clear(); sourceButton=null; genreButtons.clear(); searchInput=null; searchButton=null; searchActions.clear()
        historyManage=null; rankRefresh=null; rankSubtitle=null; rankBoardButtons.clear(); collectionBack=null; favoriteBadges.clear()
        favoriteStatus=null; favoriteCheck=null; homeUpdates=null; settingsUpdateButton=null; resumeCards.clear()
        catalogCards.clear(); cardImages.clear(); detailSeasonContainer=null
    }
    private fun <T> work(action: ()->T,done: (T)->Unit,failed: (Throwable)->Unit) {
        cancelWork()
        val ticket=generation; val scope=RequestScope(); workScope=scope
        workJob=io.submit {
            try {
                val result=scope.run(action)
                main.post {
                    val discard={ if(result is RemoteVideo) result.close(); Unit }
                    if(isDestroyed || generation!=ticket) discard()
                    else if(foreground) done(result)
                    else { deferredWork?.discard?.invoke(); deferredWork=DeferredUi({ done(result) },discard) }
                }
            } catch(e: Exception) {
                main.post {
                    if(!isDestroyed && generation==ticket) {
                        if(foreground) failed(e) else deferredWork=DeferredUi({ failed(e) })
                    }
                }
            }
        }
    }
    private fun message(parent: LinearLayout,label: String) { parent.addView(text(label,17f,muted).apply { setPadding(0,dp(28),0,dp(18)) }) }
    private fun error(parent: LinearLayout,problem: Throwable,retry: ()->Unit) {
        message(parent,"暂时无法加载，请检查网络后重试。")
        val detail=if(problem is java.net.UnknownHostException) "无法连接内容网站" else if(problem is java.net.SocketTimeoutException) "连接超时" else if(problem is org.json.JSONException) "内容解析异常" else problem.message.orEmpty().replace(Regex("https?://\\S+"),"[地址]").take(160)
        parent.addView(text(detail,13f,muted)); addButton(parent,"重试",onClick=retry).requestFocus()
    }
    private fun switchTab(next: Int) {
        leaveCollection()
        tabState[tab]=CatalogState(page,catalog,hasMore,ranking); tabFocus[tab]=catalogFocus
        tab=next; val saved=tabState[next]; page=saved?.page ?: 1; catalog=saved?.items ?: emptyList(); hasMore=saved?.hasMore ?: false; ranking=saved?.ranking; catalogFocus=tabFocus[next].orEmpty()
        showCatalog(load=(next<=2 && catalog.isEmpty() && (next!=1 || query.isNotBlank())))
    }
    private fun switchContentType(type: ContentType) {
        if(library.contentType==type) return
        leaveCollection()
        (searchInput as? EditText)?.let { query=it.text.toString().trim() }
        library.contentType=type
        selectedGenreId=""; availableGenres=emptyList()
        for(index in 0..1) { tabState.remove(index); tabFocus.remove(index) }
        releaseCatalogViews()
        page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""; homePosition=null
        showCatalog(load=(tab==0 || query.isNotBlank()),focusType=true)
    }
    private fun switchMediaSource(source: MediaSource) {
        if(library.mediaSource==source) return
        leaveCollection()
        (searchInput as? EditText)?.let { query=it.text.toString().trim() }
        library.mediaSource=source
        selectedGenreId=""; availableGenres=emptyList()
        for(index in 0..1) { tabState.remove(index); tabFocus.remove(index) }
        releaseCatalogViews()
        page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""; homePosition=null
        showCatalog(load=(tab==0 || query.isNotBlank()),focusType=true)
    }
    private fun switchGenre(genreId: String) {
        if(selectedGenreId==genreId) return
        leaveCollection()
        selectedGenreId=genreId
        tabState.remove(0); tabFocus.remove(0)
        releaseCatalogViews()
        page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""; homePosition=null
        showCatalog(load=true, focusGenre=true)
    }
    private fun showSourcePicker(anchor: TextView, inSettings: Boolean=false) {
        val sources=library.enabledSources
        val labels=sources.map { "${it.label}剧场" + (if(library.mediaSource==it) "（当前）" else "") }
        tvTools.choose("切换片源平台",labels,anchor,{ idx ->
            val target=sources.getOrNull(idx) ?: return@choose
            if(inSettings) {
                if(library.mediaSource!=target) {
                    library.mediaSource=target
                    selectedGenreId=""; availableGenres=emptyList()
                    for(index in 0..1) { tabState.remove(index); tabFocus.remove(index) }
                }
                if(anchor.tag=="settings-pill") anchor.text="${library.mediaSource.label} ›"
                else anchor.text="默认片源平台  ·  ${library.mediaSource.label}"
            } else {
                switchMediaSource(target)
            }
        })
    }
    private fun leaveCollection() {
        if(collection==null) return
        collection=null
        collectionReturn?.let { page=it.page; catalog=it.items; hasMore=it.hasMore; ranking=it.ranking }
        catalogFocus=collectionFocus; collectionReturn=null
    }
    private fun showCollection(kind: String) {
        collectionReturn=CatalogState(page,catalog,hasMore,ranking); collectionFocus=catalogFocus
        collection=kind; page=1; catalogFocus=""; showCatalog()
    }
    private fun inlineHomeFilters()=tab==0 && resources.configuration.fontScale<=1.2f && widthDp()>=900
    private fun localCatalog()=tab==3 || tab==4 || collection!=null
    private fun localItems(): List<Series> = when(collection) {
        "hot" -> collectionReturn?.items.orEmpty().filterNot { it.id in library.hidden() }
        "later" -> library.later()
        "updates" -> library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0)>0 }
        "resume" -> library.history().filterNot { library.watched(it.series.id) }.map { it.series }
        else -> if(tab==3) library.favorites() else library.history().map { it.series }
    }
    private fun showCatalog(load: Boolean=false,focusNav: Boolean=false,focusType: Boolean=false,focusGenre: Boolean=false,focusRankBoard: Boolean=false) {
        initialCatalogPending=false; restoreStoppedPage=false; pendingDetail=null
        // Never cache a new page number with the previous page's results while a request is pending.
        if(load) {
            val cached=if(tab==0 && page==1 && selectedGenreId.isEmpty() && library.mediaSource==MediaSource.HONGGUO) library.cachedHome(library.contentType) else null
            catalog=cached?.items ?: emptyList(); hasMore=cached?.hasMore ?: false; ranking=null; homeFromCache=cached!=null
        }
        invalidatePage(); screen="catalog"; releaseCatalogViews(); val container=base()
        if(foreground && library.isLoaded && !favoriteMonitor.running) main.post { if(foreground && screen=="catalog") favoriteMonitor.check() }
        val top=row().apply { setPadding(0,0,0,dp(8)) }
        val brand=row()
        brand.addView(ImageView(this).apply { setImageResource(com.hongguotv.nativeapp.R.drawable.app_icon) },lp(dp(34),dp(34)).apply { rightMargin=dp(9) })
        brand.addView(text("宏果TV",22f).apply { typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL) })
        top.addView(brand,lp(dp(136),dp(44)))
        listOf(
            UiText.t("首頁","首页"),
            UiText.t("搜尋","搜索"),
            UiText.t("排行榜","排行榜"),
            UiText.t("收藏","收藏"),
            UiText.t("最近觀看","最近观看"),
            UiText.t("設定","设置")
        ).forEachIndexed { index,label ->
            val displayLabel=if(index==5 && updater.hasUpdate) UiText.t("設定 · 有新版","设置 · 有新版") else label
            val item=addButton(top,displayLabel,index==tab) { switchTab(index) }
            fun paint(focused: Boolean) {
                item.setTextColor(if(focused) bg else if(index==tab) accent else muted)
                item.background=rounded(if(focused) white else if(index==tab) Color.rgb(48,32,29) else Color.TRANSPARENT)
                item.setTypeface(null,if(focused || index==tab) Typeface.BOLD else Typeface.NORMAL)
            }
            paint(false); item.setOnFocusChangeListener { _,focused -> paint(focused) }; nav+=item
        }
        container.addView(top)
        container.addView(View(this).apply { setBackgroundColor(TvStyle.outline) },lp(-1,dp(1)).apply { bottomMargin=dp(6) })
        if(tab==5) {
            val scroll=ScrollView(this); val body=column(); scroll.addView(body); container.addView(scroll,lp(-1,0).apply { weight=1f })
            settings(body); if(focusNav) nav[tab].requestFocus(); return
        }
        if(tab<=1) {
            val types=row().apply { setPadding(0,dp(8),0,dp(6)) }
            if(!inlineHomeFilters()) types.addView(text("片库",12f,muted),lp(dp(42),-2))
            ContentType.entries.forEach { type ->
                typeButtons[type]=addButton(types,UiText.contentType(type.storedValue),library.contentType==type) { switchContentType(type) }
                    .apply { isSelected=library.contentType==type; nextFocusUpId=nav[tab].id }
            }
            lateinit var srcBtn: TextView
            srcBtn=addButton(types,UiText.t("片源：","片源：")+UiText.sourceLabel(library.mediaSource.storedValue,library.mediaSource.label),library.mediaSource!=MediaSource.HONGGUO) { showSourcePicker(srcBtn,false) }
                .apply { nextFocusUpId=nav[tab].id }
            sourceButton=srcBtn
            if(inlineHomeFilters()) {
                top.addView(Space(this),lp(0,1).apply { weight=1f })
                (typeButtons.values + listOfNotNull(sourceButton)).forEach { view -> (view as TextView).apply { textSize=12f; minHeight=dp(34); setPadding(dp(12),dp(7),dp(12),dp(7)) } }
                types.setPadding(0,0,0,0); top.addView(types)
            } else {
                if(tab==0) types.addView(text("长按确认 · 管理片单",12f,muted).apply { setPadding(dp(14),0,0,0) })
                container.addView(types)
            }
            nav.forEach { it.nextFocusDownId=typeButtons.getValue(library.contentType).id }
        }
        if(tab==0 && collection==null && library.mediaSource in setOf(MediaSource.HONGGUO,MediaSource.XIFAN,MediaSource.HEMA)) {
            val genres=if(availableGenres.isNotEmpty()) availableGenres else if(library.mediaSource in setOf(MediaSource.XIFAN,MediaSource.HEMA)) {
                listOf(GenreFilter("","全部推荐"))
            } else repository.defaultGenres(library.contentType)
            val genreScroll=HorizontalScrollView(this).apply {
                isVerticalScrollBarEnabled=false
                isHorizontalScrollBarEnabled=false
                setPadding(0,dp(2),0,dp(6))
            }
            val genreRow=row()
            val upTargetId=if(inlineHomeFilters()) nav[0].id else typeButtons.getValue(library.contentType).id
            genres.forEach { gf ->
                val selected=selectedGenreId==gf.id
                val btn=addButton(genreRow,gf.label,selected) { switchGenre(gf.id) }.apply {
                    textSize=13f
                    minHeight=dp(32)
                    setPadding(dp(11),dp(5),dp(11),dp(5))
                    nextFocusUpId=upTargetId
                }
                genreButtons[gf.id]=btn
            }
            genreScroll.addView(genreRow)
            container.addView(genreScroll)
            val activeGenreBtn=genreButtons[selectedGenreId] ?: genreButtons.values.firstOrNull()
            if(activeGenreBtn!=null) {
                typeButtons.values.forEach { it.nextFocusDownId=activeGenreBtn.id }
                sourceButton?.nextFocusDownId=activeGenreBtn.id
                if(inlineHomeFilters()) nav.forEach { it.nextFocusDownId=activeGenreBtn.id }
            }
        }
        if(tab==1) {
            val searchRow=row()
            val input=EditText(this).apply {
                id=View.generateViewId()
                hint=UiText.t("輸入${UiText.contentType(library.contentType.storedValue)}名稱或關鍵字（支援繁簡體）","输入${library.contentType.label}名称或关键词（支持繁简体）")
                setText(query)
                textSize=16f
                setTextColor(white)
                setHintTextColor(muted)
                isSingleLine=true
                maxLines=1
                filters=arrayOf(android.text.InputFilter.LengthFilter(80))
                imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            }
            searchRow.addView(input,lp(0,dp(45)).apply { weight=1f; rightMargin=dp(10) })
            fun search() { val next=input.text.toString().trim(); if(next.isBlank()) { input.requestFocus(); return }; runSearch(next) }
            searchInput=input
            searchButton=addButton(searchRow,UiText.t("搜尋","搜索")) { search() }
            input.nextFocusUpId=typeButtons.getValue(library.contentType).id
            searchButton?.nextFocusUpId=input.nextFocusUpId
            if(query.isNotBlank()) {
                val clearBtn=addButton(searchRow,UiText.t("清空","清空")) { query=""; input.setText(""); showCatalog() }
                clearBtn.nextFocusUpId=input.nextFocusUpId
                searchActions.add(clearBtn)
            }
            lateinit var recent: TextView
            recent=addButton(searchRow,UiText.t("歷史","历史")) { showSearchHistory(recent) }
            recent.nextFocusUpId=input.nextFocusUpId
            lateinit var phone: TextView
            phone=addButton(searchRow,UiText.t("手機輸入","手机输入")) { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken,0); tvTools.phoneInput(phone) { runSearch(it) } }
            phone.nextFocusUpId=input.nextFocusUpId
            searchActions.addAll(listOf(recent,phone))
            typeButtons.values.forEach { it.nextFocusDownId=input.id }
            input.setOnEditorActionListener { _,_,_-> search(); true }
            container.addView(searchRow)

            val showSuggestions = query.isBlank() || (catalog.isEmpty() && !load)
            if (showSuggestions) {
                val recentSearches = library.searches().take(8)
                if (recentSearches.isNotEmpty()) {
                    val recentRow = HorizontalScrollView(this).apply {
                        isVerticalScrollBarEnabled = false
                        isHorizontalScrollBarEnabled = false
                        setPadding(0, dp(6), 0, dp(2))
                    }
                    val recentChips = row()
                    recentChips.addView(text(UiText.t("最近搜尋：","最近搜索："), 13f, muted).apply { setPadding(0, dp(6), dp(6), dp(6)) })
                    recentSearches.forEach { entry ->
                        addButton(recentChips, entry.query) { runSearch(entry.query, entry.type) }.apply {
                            textSize = 13f
                            minHeight = dp(34)
                            setPadding(dp(11), dp(5), dp(11), dp(5))
                            nextFocusUpId = input.id
                        }
                    }
                    recentRow.addView(recentChips)
                    container.addView(recentRow)
                }

                val hotRow=HorizontalScrollView(this).apply {
                    isVerticalScrollBarEnabled=false
                    isHorizontalScrollBarEnabled=false
                    setPadding(0,dp(4),0,dp(4))
                }
                val hotChips=row()
                hotChips.addView(text("热门推荐：",13f,muted).apply { setPadding(0,dp(6),dp(6),dp(6)) })
                var firstChip: View?=null
                repository.hotSearches().forEach { keyword ->
                    val chip=addButton(hotChips,keyword) { runSearch(keyword) }.apply {
                        textSize=13f
                        minHeight=dp(34)
                        setPadding(dp(11),dp(5),dp(11),dp(5))
                        nextFocusUpId=input.id
                    }
                    if(firstChip==null) firstChip=chip
                }
                if(firstChip!=null) {
                    input.nextFocusDownId=firstChip!!.id
                    searchButton?.nextFocusDownId=firstChip!!.id
                }
                hotRow.addView(hotChips)
                container.addView(hotRow)
            }
        } else if(tab==2) {
            val boardLabel=UiText.t(selectedRankBoard.labelTrad,selectedRankBoard.labelSimp)
            val heading=row().apply { setPadding(0,dp(8),0,dp(4)); gravity=Gravity.CENTER_VERTICAL }
            heading.addView(text(boardLabel,25f).apply { setTypeface(null,Typeface.BOLD) },lp(0,-2).apply { weight=1f })
            rankRefresh=addButton(heading,UiText.t("刷新榜單","刷新榜单")) { repository.clearCaches(); page=1; catalogFocus=""; showCatalog(true) }.apply { nextFocusUpId=nav[tab].id }
            container.addView(heading)
            val boardScroll=HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled=false; clipToPadding=false }
            val boardRow=row().apply { setPadding(0,dp(2),0,dp(4)) }
            rankBoardButtons.clear()
            RankBoard.entries.forEach { board ->
                val active=board==selectedRankBoard
                val chip=text(UiText.t(board.labelTrad,board.labelSimp),13f,if(active) Color.rgb(20,16,14) else white).apply {
                    id=View.generateViewId(); isFocusable=true; isFocusableInTouchMode=true; isClickable=true
                    setTypeface(null,Typeface.BOLD)
                    setPadding(dp(12),dp(6),dp(12),dp(6))
                    background=TvStyle.badge(this@MainActivity,if(active) accent else surface,radius=14,border=if(active) Color.TRANSPARENT else TvStyle.outline,strokeDp=1f)
                    setOnFocusChangeListener { _,focused ->
                        val isAct=board==selectedRankBoard
                        background=TvStyle.badge(this@MainActivity,when { focused -> accent; isAct -> Color.argb(56,255,137,100); else -> surface },radius=14,border=if(focused) white else if(isAct) accent else TvStyle.outline,strokeDp=1.2f)
                        setTextColor(if(focused) Color.rgb(20,16,14) else if(isAct) Color.rgb(255,198,176) else white)
                    }
                    setOnClickListener {
                        if(selectedRankBoard!=board) {
                            selectedRankBoard=board; page=1; catalogFocus=""; ranking=null; showCatalog(true,focusRankBoard=true)
                        } else {
                            page=1; catalogFocus=""; showCatalog(true,focusRankBoard=true)
                        }
                    }
                }
                rankBoardButtons[board]=chip
                boardRow.addView(chip,lp(-2,-2).apply { rightMargin=dp(8) })
            }
            val boardList=rankBoardButtons.values.toList()
            boardList.forEachIndexed { idx,chip ->
                chip.nextFocusLeftId=boardList.getOrNull(idx-1)?.id ?: chip.id
                chip.nextFocusRightId=boardList.getOrNull(idx+1)?.id ?: rankRefresh!!.id
                chip.nextFocusUpId=nav[tab].id
            }
            rankRefresh!!.nextFocusDownId=boardList.firstOrNull()?.id ?: rankRefresh!!.id
            boardScroll.addView(boardRow)
            container.addView(boardScroll)
            rankSubtitle=text(if(load) UiText.t("正在讀取最新榜單…","正在读取最新榜单…") else ranking?.updatedText?.ifBlank { "${UiText.t("來源：紅果","来源：红果")}$boardLabel" } ?: "${UiText.t("來源：紅果","来源：红果")}$boardLabel",13f,muted)
                .apply { setPadding(0,0,0,dp(6)) }
            container.addView(rankSubtitle)
            nav.forEach { it.nextFocusDownId=rankBoardButtons[selectedRankBoard]?.id ?: rankRefresh!!.id }
        } else if(tab>2) {
            val heading=row().apply { setPadding(0,dp(14),0,dp(6)) }
            heading.addView(text(if(tab==3) "我的收藏" else "接着上次看",25f).apply { setTypeface(null,Typeface.BOLD) },lp(0,-2).apply { weight=1f })
            if(tab==3) {
                favoriteCheck=addButton(heading,"检查更新") { favoriteMonitor.check(force=true) }.apply { nextFocusUpId=nav[tab].id }
            }
            if(tab==4 && library.history().isNotEmpty()) {
                historyManage=addButton(heading,"管理记录") {
                    val rows=library.history()
                    tvTools.choose("选择要管理的观看记录",rows.map { it.series.title },historyManage,{ index -> manageHistory(rows[index].series,historyManage) },"清空记录") {
                        tvTools.confirm("清空观看记录","将删除本机所有观看进度，收藏会保留。",historyManage) { library.clearHistory(); catalogFocus=""; showCatalog() }
                    }
                }.apply { nextFocusUpId=nav[tab].id }
            }
            container.addView(heading)
            if(tab==3) {
                favoriteStatus=text(favoriteMonitor.status,13f,muted).apply { setPadding(0,0,0,dp(6)) }; container.addView(favoriteStatus)
            }
        }
        val body=column(); catalogBody=body; container.addView(body,lp(-1,0).apply { weight=1f })
        if(localCatalog()) {
            catalog=localItems(); ranking=null; page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=page*pageSize<catalog.size
        }
        if(load) {
            if(tab==0) catalogGrid(body,focusNav,focusType,loading=true,focusGenre=focusGenre)
            else {
                message(body,"正在加载…")
                when {
                    focusRankBoard && rankBoardButtons[selectedRankBoard]!=null -> {
                        val chip=rankBoardButtons[selectedRankBoard]!!
                        chip.requestFocus()
                        chip.post { (chip.parent?.parent as? HorizontalScrollView)?.smoothScrollTo((chip.left - dp(24)).coerceAtLeast(0), 0) }
                    }
                    focusType -> typeButtons[library.contentType]?.requestFocus()
                    else -> nav[tab].requestFocus()
                }
            }
            val requestTab=tab; val requestPage=page; val requestQuery=query; val requestType=library.contentType
            val requestGenre=selectedGenreId; val requestSource=library.mediaSource; val requestBoard=selectedRankBoard
            work({
                if(!library.deviceRegistered()) registerDeviceOnce()
                val result=when(requestTab) {
                    0 -> repository.home(requestPage,requestType,requestGenre,requestSource)
                    2 -> repository.ranking(requestBoard,requestPage)
                    else -> {
                        val remote=repository.search(requestQuery,requestPage,requestType,requestSource)
                        if(requestTab==1 && requestPage==1 && requestSource==MediaSource.HONGGUO) {
                            val localPool=(library.favorites()+library.history().map { it.series }+library.cachedHome(ContentType.SHORT)?.items.orEmpty()+library.cachedHome(ContentType.COMIC)?.items.orEmpty()).distinctBy { it.id }
                            val localHits=repository.fuzzyMatchLocal(requestQuery,localPool)
                            val merged=if(localHits.isEmpty()) remote.items else repository.rankSearchResults(remote.items+localHits,ChineseConverter.toSimplified(requestQuery).trim().ifEmpty { requestQuery })
                            remote.copy(items=merged)
                        } else remote
                    }
                }
                result
            }, { result ->
                if(result.genres.isNotEmpty() && requestTab==0) {
                    availableGenres=result.genres
                }
                if(requestTab==0 && requestPage==1 && requestGenre.isEmpty() && requestSource==MediaSource.HONGGUO) {
                    library.cacheHome(requestType,result.items,result.hasMore)
                }
                if(requestTab==0 && requestPage==1 && requestGenre.isEmpty() && requestSource==MediaSource.HONGGUO && (homeFromCache || tvTools.showing || updater.showing)) {
                    homeScreen?.refresh?.text="热门已更新 · 按确认查看"
                    homeScreen?.refresh?.setOnClickListener { catalog=result.items; hasMore=result.hasMore; ranking=result.ranking; showCatalog() }
                } else {
                    catalog=result.items; hasMore=result.hasMore; ranking=result.ranking
                    val keepNav=nav.any { it.hasFocus() }; val keepType=typeButtons.values.any { it.hasFocus() } || sourceButton?.hasFocus()==true
                    val keepGenre=genreButtons.values.any { it.hasFocus() }
                    val keepRankBoard=rankBoardButtons.values.any { it.hasFocus() }
                    val boardLabel=UiText.t(selectedRankBoard.labelTrad,selectedRankBoard.labelSimp)
                    rankSubtitle?.text=ranking?.updatedText?.ifBlank { "${UiText.t("來源：紅果","来源：红果")}$boardLabel" } ?: "${UiText.t("來源：紅果","来源：红果")}$boardLabel"
                    body.removeAllViews(); catalogGrid(body,keepNav || focusNav,keepType || focusType,focusGenre=keepGenre || focusGenre,focusRankBoard=keepRankBoard || focusRankBoard)
                }
            }, { problem ->
                if(requestTab==0 && requestPage==1 && requestGenre.isEmpty() && requestSource==MediaSource.HONGGUO) {
                    homeScreen?.refresh?.text=if(catalog.isNotEmpty()) "当前显示上次内容 · 联网后按确认刷新" else "热门暂时无法加载 · 按确认重试"
                    homeScreen?.refresh?.setOnClickListener { showCatalog(true) }
                    return@work
                }
                catalog=emptyList(); hasMore=false; ranking=null; rankSubtitle?.text="榜单加载失败"
                if(problem is SearchSessionExpiredException) {
                    page=1; catalogFocus=""
                    Toast.makeText(this,"搜索结果已过期，已回到第 1 页刷新",Toast.LENGTH_LONG).show()
                    showCatalog(true)
                } else {
                    body.removeAllViews()
                    error(body,problem) { showCatalog(true) }
                    if(resumeCards.isNotEmpty()) resumeCards.first().requestFocus()
                }
            })
        } else catalogGrid(body,focusNav,focusType,focusGenre=focusGenre,focusRankBoard=focusRankBoard)
    }
    private fun catalogGrid(body: LinearLayout,focusNav: Boolean,focusType: Boolean=false,loading: Boolean=false,focusGenre: Boolean=false,focusRankBoard: Boolean=false) {
        if(tab==0 && page==1 && collection==null && selectedGenreId.isEmpty() && library.mediaSource==MediaSource.HONGGUO) { renderHome(body,focusNav,focusType,loading,focusGenre); return }
        resumeCards.clear(); catalogCards.clear(); cardImages.clear(); collectionBack=null
        if(collection!=null) {
            val heading=row()
            collectionBack=addButton(heading,"‹ 返回首页") { leaveCollection(); showCatalog() }.apply {
                nextFocusUpId=typeButtons[library.contentType]?.id ?: nav[tab].id
                nextFocusDownId=id
            }
            heading.addView(text(when(collection) { "later" -> "稍后看"; "updates" -> "收藏有更新"; "hot" -> "热门发现"; else -> "接着看" },22f))
            body.addView(heading)
            typeButtons.values.forEach { it.nextFocusDownId=collectionBack!!.id }
        }
        catalogPageKey="$tab:${collection.orEmpty()}:${library.mediaSource.storedValue}:$selectedGenreId:$page:$query"
        val preview=SeriesPreview(this); selectionPreview=preview; body.addView(preview)
        val scroll=ScrollView(this).apply { isFillViewport=false; isVerticalScrollBarEnabled=false; clipToPadding=false }; catalogScroll=scroll
        val list=column(); scroll.addView(list); body.addView(scroll,lp(-1,0).apply { weight=1f })
        var restoringScroll=true
        val displayed=if(localCatalog()) catalog.drop((page-1)*pageSize).take(pageSize) else if(tab==0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
        val activeGenreView=genreButtons[selectedGenreId] ?: genreButtons.values.firstOrNull()
        if(displayed.isEmpty()) {
            message(list,if(loading) "正在加载推荐…" else when(tab) { 1 -> if(query.isBlank()) "输入关键词，用遥控器确认搜索" else "没有找到相关${library.contentType.label}，换个关键词试试"; 3 -> "在剧集详情中选择收藏，喜欢的剧就会出现在这里"; 4 -> "播放过的剧集会自动保存在这里"; else -> "本页没有更多内容" })
            if((tab<=2 || localCatalog()) && page>1) addButton(list,"上一页") { page--; showCatalog(!localCatalog()) }
            if((tab<=2 || localCatalog()) && hasMore) addButton(list,"下一页") { page++; showCatalog(!localCatalog()) }
            if(resumeCards.isNotEmpty()) {
                typeButtons.values.forEach { it.nextFocusDownId=resumeCards.first().id }
                resumeCards.forEach { it.nextFocusDownId=it.id }
            }
            if(focusGenre && activeGenreView!=null) activeGenreView.requestFocus() else if(focusType) typeButtons[library.contentType]?.requestFocus() else if(collectionBack!=null && !focusNav) collectionBack?.requestFocus() else if(focusNav || resumeCards.isEmpty()) nav[tab].requestFocus() else resumeCards.first().requestFocus()
            return
        }
        val cards=mutableListOf<View>(); val count=6; val gap=dp(14); val width=((resources.displayMetrics.widthPixels*.9f-gap*(count-1))/count).toInt()
        displayed.chunked(count).forEach { items ->
            val line=row(); line.gravity=Gravity.TOP
            items.forEachIndexed { columnIndex,item ->
                val card=column(); card.setPadding(dp(4),dp(4),dp(4),dp(9)); focusStyle(card); card.contentDescription=item.title; card.tag=item.id; catalogCards[item.id]=card
                val position=if(tab==2) ranking?.positions?.get(item.id) else null
                val artwork=FrameLayout(this); card.addView(artwork,lp(-1,((width-dp(8))/TvStyle.POSTER_ASPECT).toInt()))
                val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }; artwork.addView(image,FrameLayout.LayoutParams(-1,-1)); loadCover(image,item.cover); cardImages[item.id]=image to item.cover
                val nature=SeriesMediaTrait.detectOfficialNature(item)
                val orient=SeriesMediaTrait.detectOrientation(item)
                if(tab==2) {
                    val rankLabel=position?.rank?.let { "第 $it 名" } ?: UiText.t("名次暫無","名次暂无")
                    artwork.addView(text(rankLabel,15f).apply { setTypeface(null,Typeface.BOLD); setPadding(dp(8),dp(5),dp(8),dp(5)); background=rounded(if((position?.rank ?: Int.MAX_VALUE)<=3) accent else Color.rgb(28,31,39)) },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START))
                    card.contentDescription="$rankLabel，${item.title}，${position?.heat?.ifBlank { UiText.t("熱度暫無","热度暂无") } ?: UiText.t("熱度暫無","热度暂无")}"
                    if(nature!=null) {
                        artwork.addView(text(nature.label,10f).apply {
                            setTypeface(null,Typeface.BOLD); setTextColor(Color.WHITE)
                            setPadding(dp(5),dp(2),dp(5),dp(2)); background=TvStyle.badge(this@MainActivity,nature.badgeColor,radius=4)
                        },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.END).apply { topMargin=dp(4); rightMargin=dp(4) })
                    }
                } else if(nature!=null) {
                    artwork.addView(text(nature.label,10f).apply {
                        setTypeface(null,Typeface.BOLD); setTextColor(Color.WHITE)
                        setPadding(dp(5),dp(2),dp(5),dp(2)); background=TvStyle.badge(this@MainActivity,nature.badgeColor,radius=4)
                    },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START).apply { topMargin=dp(4); leftMargin=dp(4) })
                }
                artwork.addView(text(orient.ratioText,9.5f,Color.rgb(241,245,249)).apply {
                    setTypeface(null,Typeface.BOLD); gravity=Gravity.CENTER_VERTICAL
                    compoundDrawablePadding=dp(4)
                    setCompoundDrawables(TvStyle.screenFrame(this@MainActivity,orient.isLandscape),null,null,null)
                    setPadding(dp(6),dp(2),dp(6),dp(2)); background=TvStyle.badge(this@MainActivity,TvStyle.orientationBadgeBg,radius=4,border=TvStyle.orientationBadgeBorder,strokeDp=0.8f)
                },FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.END).apply { bottomMargin=dp(5); rightMargin=dp(5) })
                card.addView(text(item.title,14f).apply { maxLines=2; minLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(7),dp(3),0) },lp(-1,-2).apply { weight=1f })
                val progress=if(tab==4 || collection=="resume") library.progress(item.id) else null
                val badge=text(if(tab==3) library.favoriteLabel(item.id) else if(tab==2) position?.heat?.ifBlank { UiText.t("熱度暫無","热度暂无") } ?: UiText.t("熱度暫無","热度暂无") else if(progress!=null) if(library.watched(item.id)) "整剧已看完" else "第 ${progress.episodeIndex+1} 集 · ${formatTime(progress.position)}" else item.badge,12f,if(tab==2 || tab==3) accent else muted).apply { maxLines=1; minLines=1; minHeight=dp(19); ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),0,0,0) }
                card.addView(badge,lp(-1,-2)); if(tab==3) favoriteBadges[item.id]=badge
                card.setOnClickListener { catalogFocus=item.id; openDetail(item,tab==4 || collection=="resume" || collection=="updates") }
                card.setOnLongClickListener { catalogFocus=item.id; quickActions(item,card); true }
                card.setOnKeyListener { _,key,event -> if(key==KeyEvent.KEYCODE_MENU) { if(event.action==KeyEvent.ACTION_UP) { catalogFocus=item.id; quickActions(item,card) }; true } else false }
                card.setOnFocusChangeListener { _,focused -> card.background=TvStyle.card(this,focused); if(focused) { catalogFocus=item.id; loadCover(image,item.cover); preview.show(item,selectionStatus(item)); if(!restoringScroll) scroll.post { scroll.smoothScrollTo(0,when { line.top<scroll.scrollY -> line.top; line.bottom>scroll.scrollY+scroll.height -> (line.bottom-scroll.height).coerceAtLeast(0); else -> scroll.scrollY }) } } }
                // The row measures its tallest card, then stretches siblings to keep badges aligned.
                line.addView(card,lp(width,-1).apply { if(columnIndex<count-1) rightMargin=gap }); cards+=card
            }
            list.addView(line,lp(-1,-2).apply { bottomMargin=dp(10) })
        }
        val paging=row(); paging.gravity=Gravity.CENTER
        var prev: View?=null; var next: View?=null
        if(tab<=2 || localCatalog()) {
            prev=addButton(paging,"上一页") { if(page>1) { page--; catalogFocus=""; showCatalog(!localCatalog()) } }.apply { isEnabled=page>1; isFocusable=page>1; alpha=if(page>1) 1f else .4f }
            paging.addView(text(if(localCatalog()) "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页" else if(tab==2 && ranking!=null) "第 $page / ${ranking!!.totalPages} 页" else "第 $page 页",14f,muted).apply { gravity=Gravity.CENTER },lp(dp(if(tab==2) 135 else 95),dp(44)))
            next=addButton(paging,"下一页") { if(hasMore) { page++; catalogFocus=""; showCatalog(!localCatalog()) } }.apply { isEnabled=hasMore; isFocusable=hasMore; alpha=if(hasMore) 1f else .4f }
            if(collection=="hot" && !hasMore && collectionReturn?.hasMore==true) {
                next=addButton(paging,"下一批热门") { collection=null; collectionReturn=null; page=2; catalogFocus=""; showCatalog(true) }
            }
            list.addView(paging,lp(-1,dp(50)))
        }
        val firstRankChip=if(tab==2) rankBoardButtons[selectedRankBoard] ?: rankBoardButtons.values.firstOrNull() else null
        cards.forEachIndexed { index,card ->
            card.nextFocusLeftId=if(index%count==0) card.id else cards[index-1].id
            card.nextFocusRightId=if(index%count==count-1 || index==cards.lastIndex) card.id else cards[index+1].id
            card.nextFocusUpId=if(index<count) (searchInput?.id ?: collectionBack?.id ?: activeGenreView?.id ?: typeButtons[library.contentType]?.id ?: firstRankChip?.id ?: rankRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: resumeCards.getOrNull(minOf(index,2))?.id ?: nav[tab].id) else cards[index-count].id
            card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else if(index/count<cards.lastIndex/count) cards.last().id else next?.takeIf { it.isFocusable }?.id ?: prev?.takeIf { it.isFocusable }?.id ?: card.id
        }
        nav.forEach { it.nextFocusDownId=typeButtons[library.contentType]?.id ?: firstRankChip?.id ?: rankRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: cards.first().id }
        rankBoardButtons.values.forEach { it.nextFocusDownId=cards.first().id }
        rankRefresh?.nextFocusDownId=if(tab==2) (firstRankChip?.id ?: cards.first().id) else cards.first().id
        historyManage?.nextFocusDownId=cards.first().id
        favoriteCheck?.nextFocusDownId=cards.first().id
        collectionBack?.nextFocusDownId=cards.first().id
        genreButtons.values.forEach { it.nextFocusDownId=cards.first().id }
        resumeCards.forEachIndexed { index,v -> v.nextFocusDownId=cards[minOf(index,cards.lastIndex)].id }
        if(resumeCards.isNotEmpty()) cards.take(count).forEachIndexed { index,v -> v.nextFocusUpId=resumeCards[minOf(index,resumeCards.lastIndex)].id }
        else homeUpdates?.let { updates -> updates.nextFocusUpId=activeGenreView?.id ?: typeButtons[library.contentType]?.id ?: nav[0].id; updates.nextFocusDownId=cards.first().id; cards.take(count).forEach { it.nextFocusUpId=updates.id } }
        val downFromType=searchInput?.id ?: collectionBack?.id ?: activeGenreView?.id ?: resumeCards.firstOrNull()?.id ?: homeUpdates?.id ?: cards.first().id
        typeButtons.values.forEach { it.nextFocusDownId=downFromType }
        sourceButton?.nextFocusDownId=downFromType
        searchInput?.nextFocusDownId=cards.first().id
        searchButton?.nextFocusDownId=cards[minOf(4,cards.lastIndex)].id
        searchActions.forEach { it.nextFocusDownId=cards[minOf(4,cards.lastIndex)].id }
        if(focusRankBoard && firstRankChip!=null) {
            firstRankChip.requestFocus()
            firstRankChip.post { (firstRankChip.parent?.parent as? HorizontalScrollView)?.smoothScrollTo((firstRankChip.left - dp(24)).coerceAtLeast(0), 0) }
        } else if(focusGenre && activeGenreView!=null) activeGenreView.requestFocus() else if(focusType) typeButtons[library.contentType]?.requestFocus() else if(focusNav) nav[tab].requestFocus()
        else if(resumeCards.isNotEmpty() && (catalogFocus.isEmpty() || catalogFocus.startsWith("resume:"))) (resumeCards.firstOrNull { it.tag==catalogFocus } ?: resumeCards.first()).requestFocus()
        else cards[displayed.indexOfFirst { it.id==catalogFocus }.coerceAtLeast(0)].requestFocus()
        val savedScroll=scrollPositions[catalogPageKey]
        scroll.post {
            if(catalogScroll!==scroll) return@post
            val idealHeight=((width-dp(8))/TvStyle.POSTER_ASPECT).toInt()
            cards.forEach { view ->
                val card=view as LinearLayout
                val image=card.getChildAt(0)
                val textHeight=card.paddingTop+card.paddingBottom+(1 until card.childCount).sumOf { card.getChildAt(it).measuredHeight }
                val target=if(tab==1) idealHeight else minOf(idealHeight,(scroll.height-textHeight-dp(4)).coerceAtLeast(dp(120)))
                if(image.layoutParams.height!=target) image.layoutParams=image.layoutParams.apply { height=target }
            }
            scroll.post settle@{
                if(catalogScroll!==scroll) return@settle
                savedScroll?.let { scroll.scrollTo(0,it) }
                (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                    val y=when {
                        line.top<scroll.scrollY -> line.top
                        line.bottom>scroll.scrollY+scroll.height -> if(line.height>=scroll.height) line.top else line.bottom-scroll.height
                        else -> scroll.scrollY
                    }
                    scroll.scrollTo(0,y.coerceAtLeast(0))
                }
                restoringScroll=false
            }
        }
    }
    private fun selectionStatus(series: Series): String {
        val progress=library.progress(series.id)
        return listOf(if(library.favorite(series.id)) "已收藏" else "",if(library.queued(series.id)) "稍后看" else "",
            if(library.watched(series.id)) "整剧已看完" else progress?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
    }
    private fun renderHome(body: LinearLayout,focusNav: Boolean,focusType: Boolean,loading: Boolean,focusGenre: Boolean=false) {
        homeUpdateCount=library.updatedFavorites()
        val preview=SeriesPreview(this); selectionPreview=preview; body.addView(preview)
        val activeGenreView=genreButtons[selectedGenreId] ?: genreButtons.values.firstOrNull()
        val top=activeGenreView ?: if(inlineHomeFilters()) nav[0] else typeButtons.getValue(library.contentType)
        val home=HomeScreen(this,top,::loadCover,{ item,label -> preview.show(item,if(label.startsWith("第 ")) selectionStatus(item) else listOf(label,selectionStatus(item)).filter { it.isNotBlank() }.joinToString(" · ")) },
            { item,resume -> openDetail(item,resume) },::quickActions,{ catalogFocus=it })
        homeScreen=home; body.addView(home,lp(-1,0).apply { weight=1f })
        val hot=catalog.filterNot { it.id in library.hidden() }
        home.render(homeShelves(),catalogFocus,!focusNav && !focusType && !focusGenre,
            if(hasMore) { { page=2; catalogFocus=""; showCatalog(true) } } else null,homePosition)
        home.refresh.text=if(loading) if(homeFromCache) "已显示上次内容 · 正在更新热门…" else "正在更新热门…" else "刷新热门"
        home.refresh.setOnClickListener { showCatalog(true) }
        if(activeGenreView!=null) {
            genreButtons.values.forEach { it.nextFocusDownId=home.firstId() }
            typeButtons.values.forEach { it.nextFocusDownId=activeGenreView.id }
            sourceButton?.nextFocusDownId=activeGenreView.id
            if(inlineHomeFilters()) nav.forEach { it.nextFocusDownId=activeGenreView.id }
        } else {
            typeButtons.values.forEach { it.nextFocusDownId=home.firstId() }
            sourceButton?.nextFocusDownId=home.firstId()
            if(inlineHomeFilters()) nav.forEach { it.nextFocusDownId=home.firstId() }
        }
        if(focusGenre && activeGenreView!=null) activeGenreView.requestFocus() else if(focusNav) nav[0].requestFocus() else if(focusType) typeButtons.getValue(library.contentType).requestFocus()
        if(hot.isNotEmpty() && !homeContentLogged) {
            homeContentLogged=true
            body.post { android.util.Log.i("HongguoTV","Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}") }
        }
        if(launchStarted>0) {
            val started=launchStarted; launchStarted=0
            body.post { android.util.Log.i("HongguoTV","Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}") }
        }
    }
    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent=library.history().filterNot { library.watched(it.series.id) }
        val updates=library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0)>0 }
        val later=library.later(); val hidden=library.hidden(); val hot=catalog.filterNot { it.id in hidden }
        return listOf(
            HomeScreen.Shelf("resume","接着看",recent.take(8).map { p -> HomeScreen.Entry(p.series,
                "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",true,
                if(p.duration>0) (p.position*100/p.duration).toInt().coerceIn(0,100) else null) },
                if(recent.size>8) { { showCollection("resume") } } else null),
            HomeScreen.Shelf("updates","收藏有更新",updates.take(8).map { HomeScreen.Entry(it,library.favoriteLabel(it.id),true) },
                if(updates.size>8) { { showCollection("updates") } } else null),
            HomeScreen.Shelf("later","稍后看",later.take(10).map { HomeScreen.Entry(it,"稍后看 · 长按管理") },
                if(later.size>10) { { showCollection("later") } } else null),
            HomeScreen.Shelf("hot","热门发现 · ${library.contentType.label}",hot.take(10).map { HomeScreen.Entry(it,it.badge.ifBlank { "查看剧集" }) },
                if(hot.size>10) { { showCollection("hot") } } else null))
    }
    private fun refreshLibraryCards(changedId: String,removed: Boolean=false) {
        if(screen!="catalog") return
        val home=homeScreen
        if(home!=null) { home.updateShelves(homeShelves(),requestFocus=true); home.refreshSelection(); return }
        if(removed && (localCatalog() || tab==0)) {
            val oldIds=catalogCards.keys.toList(); val index=oldIds.indexOf(changedId).coerceAtLeast(0)
            if(localCatalog()) {
                catalog=localItems(); page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=page*pageSize<catalog.size
            }
            val remaining=if(localCatalog()) catalog.drop((page-1)*pageSize).take(pageSize) else catalog.filterNot { it.id in library.hidden() }
            catalogFocus=remaining.getOrNull(index.coerceAtMost((remaining.size-1).coerceAtLeast(0)))?.id.orEmpty()
            val y=catalogScroll?.scrollY ?: 0; scrollPositions[catalogPageKey]=y
            artwork.cancelPage(); favoriteBadges.clear()
            catalogBody?.let { body -> body.removeAllViews(); catalogGrid(body,false) }
        } else {
            catalog.firstOrNull { it.id==changedId }?.let { selectionPreview?.show(it,selectionStatus(it)) }
            favoriteBadges[changedId]?.text=library.favoriteLabel(changedId)
        }
    }
    private fun copyTitleToClipboard(title: String) {
        runCatching {
            val clipboard=getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("宏果TV 剧名", title))
        }
    }
    private fun copyAndSearchTitle(rawTitle: String, autoSearch: Boolean) {
        val target=if(autoSearch) SeriesSeasons.base(rawTitle).ifBlank { rawTitle.trim() } else rawTitle.trim()
        if(target.isEmpty()) return
        copyTitleToClipboard(target)
        if(autoSearch) {
            Toast.makeText(this,UiText.t("已複製「$target」並搜尋","已复制「$target」并搜索"),Toast.LENGTH_SHORT).show()
            runSearch(target,library.contentType)
        } else {
            query=target; tab=1; page=1; catalogFocus=""
            Toast.makeText(this,UiText.t("已複製到搜尋框，可用遙控器修改","已复制到搜索框，可用遥控器修改"),Toast.LENGTH_SHORT).show()
            showCatalog(false)
            main.post { searchInput?.requestFocus() }
        }
    }
    private fun quickActions(series: Series,anchor: View) {
        val labels=mutableListOf(
            if(library.progress(series.id)!=null) UiText.t("繼續觀看","继续观看") else UiText.t("直接播放","直接播放"),
            if(library.favorite(series.id)) UiText.t("取消收藏","取消收藏") else UiText.t("收藏這部劇","收藏这部剧"),
            if(library.queued(series.id)) UiText.t("移出稍後看","移出稍后看") else UiText.t("加入稍後看","加入稍后看"),
            UiText.t("查看劇集詳情","查看剧集详情"),
            UiText.t("搜同系列（免打字）","搜同系列（免打字）"))
        if(tab==0) labels+=UiText.t("不在熱門推薦中顯示","不在热门推荐中显示")
        if(tab==4) labels+=UiText.t("管理觀看紀錄","管理观看记录")
        tvTools.choose(series.title,labels,anchor,{ choice ->
            when(choice) {
                0 -> openDetail(series,true)
                1 -> { val added=library.toggle(series); Toast.makeText(this,if(added) "已收藏" else "已取消收藏",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && (tab==3 || collection=="updates")); if(added) favoriteMonitor.check() }
                2 -> { val added=library.toggleLater(series); Toast.makeText(this,if(added) "已加入稍后看" else "已移出稍后看",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && collection=="later") }
                3 -> openDetail(series)
                4 -> copyAndSearchTitle(series.title,true)
                5 -> if(tab==4) manageHistory(series,anchor) else { library.hide(series.id); Toast.makeText(this,"已隐藏热门推荐，可在设置中恢复",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,true) }
            }
        })
    }
    private fun settingsUpdateLabel() = if (updater.hasUpdate) UiText.t("發現新版 ${updater.availableVersionName ?: ""}","发现新版 ${updater.availableVersionName ?: ""}") else UiText.t("v${BuildConfig.VERSION_NAME} 最新","v${BuildConfig.VERSION_NAME} 最新")
    private fun refreshUpdateLabels() {
        (nav.getOrNull(5) as? TextView)?.text = if (updater.hasUpdate) UiText.t("設定 · 有新版","设置 · 有新版") else UiText.t("設定","设置")
        settingsUpdateButton?.let { pill ->
            pill.text = settingsUpdateLabel()
            pill.background = TvStyle.badge(this, if (updater.hasUpdate) accent else Color.rgb(34, 44, 58), radius = 12,
                border = if (updater.hasUpdate) Color.TRANSPARENT else TvStyle.outline, strokeDp = 1f)
            pill.setTextColor(if (updater.hasUpdate) Color.rgb(20, 16, 14) else muted)
        }
    }
    private fun refreshFavoriteLabels() {
        if(screen!="catalog" || !library.isLoaded) return
        favoriteBadges.forEach { (id,label) -> val value=library.favoriteLabel(id); if(label.text.toString()!=value) label.text=value }
        favoriteStatus?.text=favoriteMonitor.status
        favoriteCheck?.text=if(favoriteMonitor.running) "正在检查…" else "检查更新"
        homeUpdates?.text="收藏更新 ${library.updatedFavorites()} 部"
        val home=homeScreen
        if(screen=="catalog" && tab==0 && page==1 && collection==null && home!=null && library.updatedFavorites()!=homeUpdateCount) {
            // A stable resume key can be restored without moving the user's selection.
            if(!tvTools.showing && !updater.showing && currentFocus?.tag?.toString()?.startsWith("resume:")==true) {
                homeUpdateCount=library.updatedFavorites(); home.updateShelves(homeShelves())
            } else {
                home.refresh.text="收藏更新 ${library.updatedFavorites()} 部 · 按确认查看"
                home.refresh.setOnClickListener { showCatalog() }
            }
        }
    }
    private fun settings(parent: LinearLayout) {
        val header = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        val accentBar = View(this).apply { background = TvStyle.badge(this@MainActivity, accent, radius = 3) }
        header.addView(accentBar, lp(dp(4), dp(22)).apply { rightMargin = dp(10) })
        val titleCol = column().apply {
            addView(text(UiText.t("設定","设置"), 22f, white).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
            addView(text(UiText.t("偏好自動儲存於本機，下一部劇繼續沿用","偏好自动保存于本机，下一部剧继续沿用"), 11f, muted).apply { setPadding(0, dp(1), 0, 0) })
        }
        header.addView(titleCol, lp(0, -2).apply { weight = 1f })
        val versionBadge = text("宏果TV  v${BuildConfig.VERSION_NAME}", 11f, Color.rgb(226, 232, 240)).apply {
            setPadding(dp(11), dp(5), dp(11), dp(5))
            background = TvStyle.badge(this@MainActivity, surface, radius = 14, border = TvStyle.outline, strokeDp = 1f)
        }
        header.addView(versionBadge, lp(-2, -2))
        parent.addView(header)

        val grid = row().apply { gravity = Gravity.TOP }
        val leftCol = column()
        val rightCol = column()
        grid.addView(leftCol, lp(0, -2).apply { weight = 1f; rightMargin = dp(14) })
        grid.addView(rightCol, lp(0, -2).apply { weight = 1f })
        parent.addView(grid)

        fun sectionCard(col: LinearLayout, title: String, subtitle: String, isLast: Boolean = false): LinearLayout {
            val card = column().apply {
                setPadding(dp(14), dp(10), dp(14), dp(6))
                background = TvStyle.shape(this@MainActivity, surface, TvStyle.outline, radius = 12)
            }
            val headRow = row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), 0, dp(2), dp(7))
            }
            headRow.addView(text(title, 14f, white).apply { setTypeface(null, Typeface.BOLD) }, lp(0, -2).apply { weight = 1f })
            headRow.addView(text(subtitle, 10f, muted))
            card.addView(headRow)
            col.addView(card, lp(-1, -2).apply { if (!isLast) bottomMargin = dp(10) })
            return card
        }

        fun stylePill(pill: TextView, active: Boolean, emphasis: Boolean = false) {
            val bgColor = when {
                emphasis -> accent
                active -> Color.argb(46, 255, 137, 100)
                else -> Color.rgb(34, 44, 58)
            }
            val borderColor = when {
                emphasis -> Color.TRANSPARENT
                active -> Color.argb(140, 255, 137, 100)
                else -> TvStyle.outline
            }
            val txtColor = when {
                emphasis -> Color.rgb(20, 16, 14)
                active -> Color.rgb(255, 184, 160)
                else -> Color.rgb(203, 213, 225)
            }
            pill.background = TvStyle.badge(this, bgColor, radius = 12, border = borderColor, strokeDp = 1f)
            pill.setTextColor(txtColor)
        }

        data class SettingTile(val row: LinearLayout, val pill: TextView)

        fun settingTile(
            card: LinearLayout,
            title: String,
            desc: String,
            pillText: String,
            active: Boolean = false,
            emphasis: Boolean = false,
            onClick: (TextView) -> Unit
        ): SettingTile {
            val tile = row().apply {
                id = View.generateViewId()
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isClickable = true
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = TvStyle.shape(this@MainActivity, Color.rgb(16, 21, 29), Color.argb(70, 43, 55, 70), radius = 9)
            }
            val labelCol = column().apply {
                addView(text(title, 13f, white).apply { setTypeface(null, Typeface.BOLD); maxLines = 1 })
                addView(text(desc, 10f, muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(1), 0, 0) })
            }
            tile.addView(labelCol, lp(0, -2).apply { weight = 1f; rightMargin = dp(10) })
            val pill = text(pillText, 11f).apply {
                tag = "settings-pill"
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(10), dp(3), dp(10), dp(3))
                gravity = Gravity.CENTER
            }
            stylePill(pill, active, emphasis)
            tile.addView(pill, lp(-2, -2))
            tile.setOnClickListener { onClick(pill) }
            tile.setOnFocusChangeListener { _, focused ->
                tile.background = TvStyle.shape(
                    this@MainActivity,
                    if (focused) TvStyle.raised else Color.rgb(16, 21, 29),
                    if (focused) accent else Color.argb(70, 43, 55, 70),
                    radius = 9
                )
            }
            card.addView(tile, lp(-1, -2).apply { bottomMargin = dp(5) })
            return SettingTile(tile, pill)
        }

        val playbackCard = sectionCard(leftCol, UiText.t("播放與畫質","播放与画质"), UiText.t("全域預設 · 播放中可隨時調整","全局默认 · 播放中可随时改"))
        val behaviorCard = sectionCard(leftCol, UiText.t("連播與互動","连播与互动"), UiText.t("開關即時生效","开关即时生效"), isLast = true)
        val networkCard = sectionCard(rightCol, UiText.t("片源與網路","片源与网络"), UiText.t("切換入口與連線方式","切换入口与连接方式"))
        val appCard = sectionCard(rightCol, UiText.t("應用與資料","应用与数据"), UiText.t("語言、更新與本機紀錄","语言、更新与本机记录"), isLast = true)

        val qualityTile = settingTile(playbackCard, UiText.t("預設清晰度","默认清晰度"), UiText.t("優先選擇的最高畫質","优先选择的最高画质"), "${library.maxQuality}P ›") { pill ->
            showQualityPicker(pill, false)
        }
        val speedTile = settingTile(playbackCard, UiText.t("預設倍速","默认倍速"), UiText.t("所有劇集開播時的播放速度","所有剧集开播时的播放速度"), "${PlaybackSpeed.label(library.playbackSpeed)} ›") { pill ->
            showSpeedPicker(pill, false)
        }
        val frameTile = settingTile(playbackCard, UiText.t("畫面模式","画面模式"), UiText.t("維持比例或等比填滿螢幕","适应比例或等比铺满屏幕"), "${UiText.frameModeLabel(library.frameMode.name, library.frameMode.label)} ›") { pill ->
            showFramePicker(pill, false)
        }

        val autoNextTile = settingTile(
            behaviorCard, UiText.t("自動連播","自动连播"), UiText.t("本集結束後自動播放下一集","本集结束后自动播放下一集"),
            if (library.autoNext) UiText.t("已開啟","已开启") else UiText.t("已關閉","已关闭"), active = library.autoNext
        ) { pill ->
            library.autoNext = !library.autoNext
            pill.text = if (library.autoNext) UiText.t("已開啟","已开启") else UiText.t("已關閉","已关闭")
            stylePill(pill, library.autoNext)
        }
        val seamlessTile = settingTile(
            behaviorCard, UiText.t("無縫換集","无缝换集"), UiText.t("提前預載下一集減少等待","提前预加载下一集减少等待"),
            if (library.seamlessNext) UiText.t("已開啟","已开启") else UiText.t("已關閉","已关闭"), active = library.seamlessNext
        ) { pill ->
            library.seamlessNext = !library.seamlessNext
            pill.text = if (library.seamlessNext) UiText.t("已開啟","已开启") else UiText.t("已關閉","已关闭")
            stylePill(pill, library.seamlessNext)
        }
        val danmakuTile = settingTile(
            behaviorCard, UiText.t("時間軸彈幕","时间轴弹幕"), UiText.t("播放時顯示觀眾彈幕","播放时显示观众弹幕"),
            if (library.danmakuEnabled) UiText.t("已開啟","已开启") else UiText.t("已關閉","已关闭"), active = library.danmakuEnabled
        ) { pill ->
            library.danmakuEnabled = !library.danmakuEnabled
            pill.text = if (library.danmakuEnabled) UiText.t("已開啟","已开启") else UiText.t("已關閉","已关闭")
            stylePill(pill, library.danmakuEnabled)
        }

        val sourceTile = settingTile(networkCard, UiText.t("預設片源平台","默认片源平台"), UiText.t("啟動首頁時載入的內容來源","启动首页时加载的内容源"), "${UiText.sourceLabel(library.mediaSource.storedValue, library.mediaSource.label)} ›") { pill ->
            showSourcePicker(pill, true)
        }
        lateinit var sourceManageTile: SettingTile
        sourceManageTile = settingTile(
            networkCard, UiText.t("片源開關管理","片源开关管理"), UiText.t("管理顯示的片源（紅果固定開啟）","管理显示的片源（红果始终开启）"),
            "${library.enabledSources.size} / ${MediaSource.entries.size} ${UiText.t("開啟","开启")} ›"
        ) { pill ->
            fun chooseSource(selectedIndex: Int = 0) {
                val sources = MediaSource.entries
                val labels = sources.map {
                    "${UiText.sourceLabel(it.storedValue, it.label)}  ·  " + when {
                        it == MediaSource.HONGGUO -> UiText.t("固定開啟","始终开启")
                        it in library.enabledSources -> UiText.t("開啟","开启")
                        else -> UiText.t("關閉","关闭")
                    }
                }
                tvTools.choose(UiText.t("片源開關（紅果固定開啟）","片源开关（红果始终开启）"), labels, sourceManageTile.row, { idx ->
                    val source = sources.getOrNull(idx) ?: return@choose
                    if (source != MediaSource.HONGGUO) {
                        library.setSourceEnabled(source, source !in library.enabledSources)
                        selectedGenreId = ""; availableGenres = emptyList()
                        tabState.clear(); tabFocus.clear()
                        releaseCatalogViews()
                        page = 1; catalog = emptyList(); hasMore = false; ranking = null; catalogFocus = ""; homePosition = null
                        sourceTile.pill.text = "${UiText.sourceLabel(library.mediaSource.storedValue, library.mediaSource.label)} ›"
                        pill.text = "${library.enabledSources.size} / ${MediaSource.entries.size} ${UiText.t("開啟","开启")} ›"
                    }
                    main.post { if (screen == "catalog" && tab == 5) chooseSource(idx) }
                }, selectedIndex = selectedIndex)
            }
            chooseSource()
        }
        val egressTile = settingTile(
            networkCard, UiText.t("網路出口","网络出口"), UiText.t("IPv6 不通導致逾時時改用僅 IPv4","半残 IPv6 导致超时时改用仅 IPv4"),
            if (library.ipv4Only) UiText.t("僅 IPv4","仅 IPv4") else UiText.t("自動","自动"), active = library.ipv4Only
        ) { pill ->
            library.ipv4Only = !library.ipv4Only
            pill.text = if (library.ipv4Only) UiText.t("僅 IPv4","仅 IPv4") else UiText.t("自動","自动")
            stylePill(pill, library.ipv4Only)
            Toast.makeText(this, if (library.ipv4Only) UiText.t("已切換為僅 IPv4 出口","已切换为仅 IPv4 出口") else UiText.t("已恢復自動網路出口","已恢复自动网络出口"), Toast.LENGTH_SHORT).show()
        }
        lateinit var doctorTile: SettingTile
        doctorTile = settingTile(
            networkCard, UiText.t("AI 自檢修復","AI 自检修复"),
            UiText.t("多輪探測排行榜與線路狀態，一鍵修復常見問題","多轮探测排行榜与线路状态，一键修复常见问题"),
            UiText.t("檢測 ›","检测 ›")
        ) { showDoctorDialog(doctorTile.row, egressTile.pill) }

        val langTile = settingTile(
            appCard, UiText.t("介面語言","界面语言"), UiText.t("預設台灣正體中文，可隨時切換簡體","默认台湾正体中文，可随时切换简体"),
            if (library.traditionalUi) "正體中文" else "简体中文", active = library.traditionalUi
        ) {
            library.traditionalUi = !library.traditionalUi
            showCatalog(focusNav = false)
            main.post { Toast.makeText(this, if (library.traditionalUi) "已切換為正體中文" else "已切换为简体中文", Toast.LENGTH_SHORT).show() }
        }
        lateinit var updatesTile: SettingTile
        updatesTile = settingTile(
            appCard, UiText.t("檢查更新","检查更新"), UiText.t("檢查並安裝 宏果TV 新版本","检查并安装 宏果TV 新版本"),
            settingsUpdateLabel(), emphasis = updater.hasUpdate
        ) { updater.show(updatesTile.row) }
        settingsUpdateButton = updatesTile.pill

        lateinit var backupTile: SettingTile
        backupTile = settingTile(appCard, UiText.t("手機備份與還原","手机备份与恢复"), UiText.t("掃碼匯出或合併收藏與觀看進度","扫码导出或合并收藏与观看进度"), UiText.t("掃碼 ›","扫码 ›")) {
            runCatching { LibraryBackup.encode(library.snapshot()) }.onSuccess { encoded ->
                tvTools.libraryTransfer(encoded, backupTile.row) { data, restoreSettings ->
                    favoriteMonitor.stop(); library.restore(data, restoreSettings)
                    tabState.clear(); tabFocus.clear(); catalogFocus = ""; page = 1
                    showCatalog(); favoriteMonitor.check()
                    Toast.makeText(this, UiText.t("紀錄已合併還原","记录已合并恢复"), Toast.LENGTH_LONG).show()
                }
            }.onFailure { tvTools.info(UiText.t("無法產生備份","无法生成备份"), UiText.t("本機紀錄暫時無法匯出，請重試。","本机记录暂时无法导出，请重试。"), backupTile.row) }
        }
        val hiddenTile = settingTile(
            appCard, UiText.t("恢復隱藏推薦","恢复隐藏推荐"), UiText.t("重新顯示在首頁隱藏的短劇","重新显示在首页隐藏的短剧"),
            "${library.hidden().size} ${UiText.t("部","部")} ›"
        ) { pill ->
            library.unhideAll()
            pill.text = "0 ${UiText.t("部","部")} ›"
            Toast.makeText(this, UiText.t("熱門推薦已恢復","热门推荐已恢复"), Toast.LENGTH_SHORT).show()
        }
        settingTile(appCard, UiText.t("開源授權","开源许可"), UiText.t("檢視第三方元件與授權說明","查看第三方组件与授权说明"), "GPL-3.0 ›") {
            AlertDialog.Builder(this).setTitle(UiText.t("開源授權","开源许可")).setMessage("本原生版以 GPL-3.0 發布。\nAndroidX Media3 / OkHttp：Apache-2.0\nKotlin：Apache-2.0\nBouncy Castle：MIT\n完整原始碼與授權見 GitHub：Lxontw/hongguoTV。").setPositiveButton(UiText.t("關閉","关闭"), null).show()
        }.let { licenseTile ->
            val left = listOf(qualityTile.row, speedTile.row, frameTile.row, autoNextTile.row, seamlessTile.row, danmakuTile.row)
            val right = listOf(sourceTile.row, sourceManageTile.row, egressTile.row, doctorTile.row, langTile.row, updatesTile.row, backupTile.row, hiddenTile.row, licenseTile.row)
            listOf(left, right).forEach { items ->
                items.forEachIndexed { index, view ->
                    view.nextFocusUpId = items.getOrNull(index - 1)?.id ?: nav[tab].id
                    view.nextFocusDownId = items.getOrNull(index + 1)?.id ?: view.id
                }
            }
            left.forEachIndexed { i, v -> v.nextFocusLeftId = v.id; v.nextFocusRightId = right.getOrNull(i)?.id ?: right.last().id }
            right.forEachIndexed { i, v -> v.nextFocusLeftId = left.getOrNull(i)?.id ?: left.last().id; v.nextFocusRightId = v.id }
            nav.forEachIndexed { idx, v -> v.nextFocusDownId = if (idx == 5) sourceTile.row.id else qualityTile.row.id }
        }
        nav[tab].requestFocus()
    }
    private fun showDoctorDialog(anchor: View, egressPill: TextView) {
        val statusView = text(UiText.t("正在啟動多輪自檢…", "正在启动多轮自检…"), 14f, muted).apply { setPadding(dp(20), dp(12), dp(20), dp(6)) }
        val logView = text("", 14f, white).apply { setPadding(dp(20), dp(4), dp(20), dp(12)); setLineSpacing(dp(4).toFloat(), 1f) }
        val container = column().apply { addView(statusView); addView(ScrollView(this@MainActivity).apply { addView(logView) }, lp(-1, dp(230))) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(UiText.t("AI 自檢修復", "AI 自检修复"))
            .setView(container)
            .setNegativeButton(UiText.t("關閉", "关闭"), null)
            .setNeutralButton(UiText.t("重新檢測", "重新检测"), null)
            .setPositiveButton(UiText.t("一鍵修復", "一键修复"), null)
            .create()
        var latestReport: PlaybackDoctor.DoctorReport? = null
        var busy = false
        fun formatStep(step: PlaybackDoctor.CheckStep): String {
            val mark = when (step.status) {
                PlaybackDoctor.Status.OK -> "✓"
                PlaybackDoctor.Status.WARN -> "!"
                PlaybackDoctor.Status.FAIL -> "✗"
            }
            val title = UiText.t(step.titleTrad, step.titleSimp)
            val detail = UiText.t(step.detailTrad, step.detailSimp)
            return "$mark $title (${step.durationMs}ms)\n   $detail"
        }
        fun runChecks() {
            if (busy || isDestroyed) return
            busy = true
            latestReport = null
            val lines = mutableListOf<String>()
            statusView.text = UiText.t("正在依序探測裝置、排行榜與主備線路…", "正在依次探测设备、排行榜与主备线路…")
            logView.text = ""
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = false
            Thread {
                val report = PlaybackDoctor.run(
                    PlaybackDoctor.Probes(
                        deviceRegistered = { library.deviceRegistered() },
                        checkRanking = { repository.comicRanking(1) },
                        checkCategory = { repository.categoryCatalog(1, ContentType.COMIC, "") },
                        ipv4Only = library.ipv4Only,
                        mediaSourceLabel = UiText.sourceLabel(library.mediaSource.storedValue, library.mediaSource.label),
                        appVersion = BuildConfig.VERSION_NAME
                    )
                ) { step ->
                    main.post {
                        if (!dialog.isShowing) return@post
                        lines += formatStep(step)
                        logView.text = lines.joinToString("\n\n")
                    }
                }
                main.post {
                    busy = false
                    if (!dialog.isShowing) return@post
                    latestReport = report
                    statusView.text = when (report.overallStatus) {
                        PlaybackDoctor.Status.OK -> UiText.t("所有項目皆正常", "所有项目均正常")
                        PlaybackDoctor.Status.WARN -> UiText.t("發現可最佳化項目，可按「一鍵修復」", "发现可优化项目，可按「一键修复」")
                        PlaybackDoctor.Status.FAIL -> UiText.t("偵測到異常，建議按「一鍵修復」", "检测到异常，建议按「一键修复」")
                    }
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = true
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = report.suggestedActions.isNotEmpty()
                }
            }.start()
        }
        fun runRepair(actions: List<PlaybackDoctor.RepairAction>) {
            if (busy || actions.isEmpty()) return
            busy = true
            statusView.text = UiText.t("正在執行一鍵修復…", "正在执行一键修复…")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = false
            Thread {
                val applied = mutableListOf<String>()
                actions.forEach { action ->
                    when (action) {
                        PlaybackDoctor.RepairAction.CLEAR_CACHES -> {
                            repository.clearCaches()
                            applied += UiText.t(action.labelTrad, action.labelSimp)
                        }
                        PlaybackDoctor.RepairAction.REFRESH_RANKING -> {
                            repository.clearCaches()
                            runCatching { repository.comicRanking(1) }
                            applied += UiText.t(action.labelTrad, action.labelSimp)
                        }
                        PlaybackDoctor.RepairAction.REREGISTER_DEVICE -> {
                            runCatching { registerDeviceOnce() }
                            applied += UiText.t(action.labelTrad, action.labelSimp)
                        }
                        PlaybackDoctor.RepairAction.ENABLE_IPV4_ONLY -> {
                            library.ipv4Only = true
                            main.post { egressPill.text = UiText.t("僅 IPv4", "仅 IPv4") }
                            applied += UiText.t(action.labelTrad, action.labelSimp)
                        }
                    }
                }
                main.post {
                    busy = false
                    if (!dialog.isShowing) return@post
                    tabState.clear(); tabFocus.clear(); ranking = null
                    Toast.makeText(this, UiText.t("已執行：", "已执行：") + applied.joinToString("、"), Toast.LENGTH_LONG).show()
                    runChecks()
                }
            }.start()
        }
        dialog.setOnDismissListener { if (anchor.isAttachedToWindow) anchor.requestFocus() }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { runChecks() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { runRepair(latestReport?.suggestedActions.orEmpty()) }
        runChecks()
    }
    private fun runSearch(value: String,type: ContentType=library.contentType) {
        val clean=value.trim(); if(clean.isEmpty() || clean.length>80) return
        (searchInput as? EditText)?.let { (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken,0) }
        if(library.contentType!=type) { library.contentType=type; for(index in 0..1) { tabState.remove(index); tabFocus.remove(index) } }
        library.rememberSearch(clean,type); query=clean; tab=1; page=1; catalogFocus=""; showCatalog(true)
    }
    private fun showSearchHistory(anchor: View) {
        val history=library.searches()
        if(history.isEmpty()) { tvTools.info("搜索历史","搜索过的剧名会保存在这里，最多保留 20 条。",anchor); return }
        tvTools.choose("搜索历史",history.map { "${it.type.label} · ${it.query}" },anchor,{ index -> runSearch(history[index].query,history[index].type) },"清空历史") {
            tvTools.confirm("清空搜索历史","清除本机保存的搜索词？",anchor) { library.clearSearches() }
        }
    }
    private fun manageHistory(series: Series,anchor: View?) {
        tvTools.choose(series.title,listOf("继续观看",if(library.watched(series.id)) "恢复未看状态" else "标记整剧已看","删除这条记录"),anchor,{ index ->
            when(index) {
                0 -> openDetail(series,true)
                1 -> { library.setWatched(series.id,!library.watched(series.id)); catalogFocus=series.id; showCatalog() }
                2 -> tvTools.confirm("删除观看记录","删除《${series.title}》的本机观看进度？收藏会保留。",anchor) { library.removeHistory(series.id); showCatalog() }
            }
        })
    }
    private fun openDetail(series: Series,resume: Boolean=false,autoplay: Boolean=true) {
        pendingDetail=series; detailAutoplay=autoplay
        invalidatePage(); releaseCatalogViews(); screen="detail"; directPlayback=resume; detail=null; synopsisExpanded=false; detailSeasons=emptyList()
        seasonsJob?.cancel(true); seasonsJob=null; ++seasonsRequestId
        val body=base(series.title); message(body,"正在加载剧集…")
        work({
            if(!library.deviceRegistered()) registerDeviceOnce()
            repository.detail(series.id)
        }, { result ->
            detail=result; detailSeasons=emptyList(); library.observeFavorite(series.id,result.episodes.size,System.currentTimeMillis(),acknowledge=true)
            SeriesMediaTrait.recordSeriesMetadata(series)
            SeriesMediaTrait.detectOfficialNature(result.series)?.let { SeriesMediaTrait.recordNature(series.id, it) }
            val progress=library.progress(series.id)
            val target=ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
            episodeIndex=target.index; group=episodeIndex/20
            if(resume) playEpisode(target.index,target.position,autoplay=detailAutoplay) else showDetail(false)
            loadSeasonsAsync(result.series)
        }, { problem -> error(body,problem) { openDetail(series,resume,detailAutoplay) } })
    }
    private fun loadSeasonsAsync(targetSeries: Series) {
        val source = MediaSource.fromSeriesOrEpisodeId(targetSeries.id)
        if (source != MediaSource.HONGGUO) return
        val reqId = ++seasonsRequestId
        seasonsJob?.cancel(true)
        seasonsJob = seasonsWorker.submit {
            val found = runCatching { repository.searchSiblings(targetSeries) }.getOrDefault(emptyList())
            if (found.size <= 1) return@submit
            main.post {
                if (isDestroyed || reqId != seasonsRequestId || detail?.series?.id != targetSeries.id) return@post
                detailSeasons = found
                if (screen == "player") {
                    playerSeasonButton?.apply {
                        text = "选季（共 ${found.size} 季）"
                        visibility = View.VISIBLE
                    }
                } else if (screen == "detail") {
                    detailSeasonContainer?.let { container ->
                        populateSeasonButtons(container, targetSeries, found)
                    }
                }
            }
        }
    }
    private fun populateSeasonButtons(container: LinearLayout, currentSeries: Series, seasons: List<Series>) {
        container.removeAllViews()
        if (seasons.size <= 1) { container.visibility = View.GONE; return }
        container.visibility = View.VISIBLE
        val seasonsPerRow = 8
        val seasonSection = row().apply { gravity = Gravity.TOP; setPadding(0, dp(4), 0, dp(6)) }
        seasonSection.addView(text("同系列各季：", 14f, muted).apply { setPadding(0, dp(8), dp(8), dp(8)) })
        val seasonGrid = column()
        seasonSection.addView(seasonGrid, lp(0, -2).apply { weight = 1f })
        val baseTitle = SeriesSeasons.base(currentSeries.title)
        seasons.chunked(seasonsPerRow).forEach { chunk ->
            val line = row().apply { setPadding(0, 0, 0, dp(6)) }
            chunk.forEach { s ->
                val isCurrent = s.id == currentSeries.id
                val label = SeriesSeasons.label(s.title, baseTitle) + (if (isCurrent) "（当前）" else "")
                addButton(line, label, isCurrent) {
                    if (!isCurrent) openDetail(s, resume = false, autoplay = false)
                }.apply {
                    textSize = 13f
                    minHeight = dp(38)
                    setPadding(dp(11), dp(6), dp(11), dp(6))
                    contentDescription = s.title + (if (isCurrent) "，当前季" else "")
                }
            }
            seasonGrid.addView(line)
        }
        container.addView(seasonSection)
    }
    private fun showDetail(focusEpisode: Boolean) {
        invalidatePage(); releaseCatalogViews(); screen="detail"; val data=detail ?: return showCatalog()
        val body=base("剧集详情")
        val scroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false }; val content=column(); scroll.addView(content); body.addView(scroll,lp(-1,0).apply { weight=1f })
        val hero=row(); hero.gravity=Gravity.TOP; hero.setPadding(0,dp(12),0,dp(12))
        val heroArtwork=FrameLayout(this)
        val image=ImageView(this).apply { scaleType=ImageView.ScaleType.FIT_CENTER }
        heroArtwork.addView(image,FrameLayout.LayoutParams(-1,-1))
        val heroNature=SeriesMediaTrait.detectOfficialNature(data.series)
        val heroOrient=SeriesMediaTrait.detectOrientation(data.series)
        if(heroNature!=null) {
            heroArtwork.addView(text(heroNature.label,11f).apply {
                setTypeface(null,Typeface.BOLD); setTextColor(Color.WHITE)
                setPadding(dp(6),dp(3),dp(6),dp(3)); background=TvStyle.badge(this@MainActivity,heroNature.badgeColor,radius=4)
            },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.START).apply { topMargin=dp(6); leftMargin=dp(6) })
        }
        heroArtwork.addView(text(heroOrient.ratioText,10f,Color.rgb(241,245,249)).apply {
            setTypeface(null,Typeface.BOLD); gravity=Gravity.CENTER_VERTICAL
            compoundDrawablePadding=dp(5)
            setCompoundDrawables(TvStyle.screenFrame(this@MainActivity,heroOrient.isLandscape),null,null,null)
            setPadding(dp(7),dp(3),dp(7),dp(3)); background=TvStyle.badge(this@MainActivity,TvStyle.orientationBadgeBg,radius=4,border=TvStyle.orientationBadgeBorder,strokeDp=0.8f)
        },FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.END).apply { bottomMargin=dp(6); rightMargin=dp(6) })
        hero.addView(heroArtwork,lp(dp(123),dp(174)).apply { rightMargin=dp(24) })
        loadCover(image,data.series.cover)
        val info=column(); hero.addView(info,lp(0,-2).apply { weight=1f })
        info.addView(text(data.series.title,26f).apply { setTypeface(null,Typeface.BOLD); maxLines=2; ellipsize=TextUtils.TruncateAt.END })
        val heroMeta=listOfNotNull("${data.episodes.size} 集", heroNature?.let { "${it.label}短剧" }, "${heroOrient.label}（${heroOrient.ratioText}）", data.series.tags.takeIf { it.isNotBlank() }).joinToString("  ·  ")
        info.addView(text(heroMeta,13f,muted).apply { maxLines=1; setPadding(0,dp(8),0,dp(8)) })
        val description=data.series.description.ifBlank { "选择剧集开始观看" }
        val synopsis=text(description,15f,muted).apply { maxLines=if(synopsisExpanded) 20 else 2; ellipsize=TextUtils.TruncateAt.END }
        info.addView(synopsis)
        val actions=row(); actions.setPadding(0,dp(12),0,0); info.addView(actions)
        val progress=library.progress(data.series.id)
        val resumeIndex=progress?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n>=0 } } ?: 0
        val resumePosition=progress?.takeIf { !it.completed && resumeIndex==it.episodeIndex }?.position ?: 0
        val watched=library.watched(data.series.id)
        val play=addButton(actions,if(watched) UiText.t("重新觀看","重新观看") else if(progress!=null && !progress.completed) UiText.t("繼續第 ${resumeIndex+1} 集","继续第 ${resumeIndex+1} 集") else UiText.t("開始觀看","开始观看")) { playEpisode(if(watched) 0 else if(progress?.completed==true) (resumeIndex+1).coerceAtMost(data.episodes.lastIndex) else resumeIndex,if(watched) 0 else resumePosition) }
        lateinit var favorite: TextView
        favorite=addButton(actions,if(library.favorite(data.series.id)) UiText.t("已收藏","已收藏") else UiText.t("收藏","收藏")) {
            favoriteMonitor.stop()
            val saved=library.toggle(data.series)
            if(saved) library.observeFavorite(data.series.id,data.episodes.size,System.currentTimeMillis(),acknowledge=true)
            favorite.text=if(saved) UiText.t("已收藏","已收藏") else UiText.t("收藏","收藏")
        }
        val searchSeriesBtn=addButton(actions,UiText.t("搜同系列","搜同系列")) {
            copyAndSearchTitle(data.series.title,true)
        }
        val copyTitleBtn=addButton(actions,UiText.t("複製劇名","复制剧名")) {
            copyAndSearchTitle(data.series.title,false)
        }
        lateinit var synopsisButton: TextView
        synopsisButton=addButton(actions,if(synopsisExpanded) UiText.t("收起簡介","收起简介") else UiText.t("完整簡介","完整简介")) {
            synopsisExpanded=!synopsisExpanded
            synopsis.maxLines=if(synopsisExpanded) 20 else 2
            synopsisButton.text=if(synopsisExpanded) UiText.t("收起簡介","收起简介") else UiText.t("完整簡介","完整简介")
            synopsisButton.post { synopsisButton.requestRectangleOnScreen(android.graphics.Rect(0,0,synopsisButton.width,synopsisButton.height),false) }
        }
        content.addView(hero)
        val seasonButtons = mutableListOf<View>()
        val seasonsPerRow = 8
        val seasonContainer = column()
        detailSeasonContainer = seasonContainer
        if(detailSeasons.size > 1) {
            val seasonSection = row().apply { gravity = Gravity.TOP; setPadding(0, dp(4), 0, dp(6)) }
            seasonSection.addView(text("同系列各季：", 14f, muted).apply { setPadding(0, dp(8), dp(8), dp(8)) })
            val seasonGrid = column()
            seasonSection.addView(seasonGrid, lp(0, -2).apply { weight = 1f })
            val baseTitle = SeriesSeasons.base(data.series.title)
            detailSeasons.chunked(seasonsPerRow).forEach { chunk ->
                val line = row().apply { setPadding(0, 0, 0, dp(6)) }
                chunk.forEach { s ->
                    val isCurrent = s.id == data.series.id
                    val label = SeriesSeasons.label(s.title, baseTitle) + (if (isCurrent) "（当前）" else "")
                    val btn = addButton(line, label, isCurrent) {
                        if (!isCurrent) openDetail(s, resume = false, autoplay = false)
                    }.apply {
                        textSize = 13f
                        minHeight = dp(38)
                        setPadding(dp(11), dp(6), dp(11), dp(6))
                        contentDescription = s.title + (if (isCurrent) "，当前季" else "")
                    }
                    seasonButtons += btn
                }
                seasonGrid.addView(line)
            }
            seasonContainer.addView(seasonSection)
        } else {
            seasonContainer.visibility = View.GONE
        }
        content.addView(seasonContainer)
        val groupRow=row(); groupRow.setPadding(0,dp(3),0,dp(5))
        val maxGroup=data.episodes.lastIndex/20; group=group.coerceIn(0,maxGroup)
        val previous=addButton(groupRow,"‹ 上一组") { if(group>0) { group--; showDetail(true) } }.apply { isEnabled=group>0; isFocusable=group>0; alpha=if(group>0) 1f else .4f }
        groupRow.addView(text("第 ${group*20+1}—${minOf((group+1)*20,data.episodes.size)} 集",16f).apply { gravity=Gravity.CENTER },lp(dp(190),dp(42)))
        val nextGroupBtn=addButton(groupRow,"下一组 ›") { if(group<maxGroup) { group++; showDetail(true) } }.apply { isEnabled=group<maxGroup; isFocusable=group<maxGroup; alpha=if(group<maxGroup) 1f else .4f }
        lateinit var jump: TextView
        jump=addButton(groupRow,"跳转集数") { tvTools.episodePicker(data.episodes.size,episodeIndex,jump) { target -> episodeIndex=target; group=target/20; showDetail(true) } }
        content.addView(groupRow)
        val episodes=mutableListOf<View>()
        (group*20 until minOf((group+1)*20,data.episodes.size)).toList().chunked(10).forEach { numbers ->
            val line=row()
            numbers.forEach { index -> val item=button("${index+1}",index==episodeIndex) { playEpisode(index,if(progress?.episodeId==data.episodes[index] && !progress.completed) progress.position else 0) }; item.contentDescription="第 ${index+1} 集"; line.addView(item,lp(0,dp(42)).apply { weight=1f; rightMargin=dp(6) }); episodes+=item }
            repeat(10-numbers.size) { line.addView(Space(this),lp(0,dp(42)).apply { weight=1f; rightMargin=dp(6) }) }
            content.addView(line,lp(-1,dp(49)))
        }
        val actionButtons = listOf(play, favorite, searchSeriesBtn, copyTitleBtn, synopsisButton)
        val groupButtons = listOf(previous, nextGroupBtn, jump).filter { it.isFocusable }
        val firstGroupTarget = groupButtons.firstOrNull() ?: episodes.firstOrNull() ?: play
        actionButtons.forEachIndexed { idx, v ->
            v.nextFocusLeftId = if (idx == 0) v.id else actionButtons[idx - 1].id
            v.nextFocusRightId = if (idx == actionButtons.lastIndex) v.id else actionButtons[idx + 1].id
            v.nextFocusDownId = seasonButtons.firstOrNull()?.id ?: firstGroupTarget.id
        }
        seasonButtons.forEachIndexed { i, v ->
            val col = i % seasonsPerRow
            v.nextFocusLeftId = if (col == 0) v.id else seasonButtons[i - 1].id
            v.nextFocusRightId = if (col == seasonsPerRow - 1 || i == seasonButtons.lastIndex) v.id else seasonButtons[i + 1].id
            v.nextFocusUpId = if (i < seasonsPerRow) play.id else seasonButtons[i - seasonsPerRow].id
            v.nextFocusDownId = if (i + seasonsPerRow < seasonButtons.size) {
                seasonButtons[i + seasonsPerRow].id
            } else if (i / seasonsPerRow < seasonButtons.lastIndex / seasonsPerRow) {
                seasonButtons.last().id
            } else {
                firstGroupTarget.id
            }
        }
        val upFromGroup = seasonButtons.firstOrNull()?.id ?: play.id
        groupButtons.forEachIndexed { idx, v ->
            v.nextFocusLeftId = if (idx == 0) v.id else groupButtons[idx - 1].id
            v.nextFocusRightId = if (idx == groupButtons.lastIndex) v.id else groupButtons[idx + 1].id
            v.nextFocusUpId = upFromGroup
            v.nextFocusDownId = episodes.firstOrNull()?.id ?: v.id
        }
        episodes.forEachIndexed { i,v ->
            v.nextFocusLeftId=if(i%10==0) v.id else episodes[i-1].id
            v.nextFocusRightId=if(i%10==9 || i==episodes.lastIndex) v.id else episodes[i+1].id
            v.nextFocusUpId=if(i>=10) episodes[i-10].id else firstGroupTarget.id
            v.nextFocusDownId=if(i+10<episodes.size) episodes[i+10].id else v.id
        }
        if(focusEpisode) episodes.getOrNull((episodeIndex-group*20).coerceIn(0,episodes.lastIndex))?.requestFocus() else play.requestFocus()
    }
    private fun playEpisode(index: Int,position: Long=0,autoplay: Boolean=true,recovering: Boolean=false) {
        updater.interrupt()
        val data=detail ?: return
        val playbackStarted=android.os.SystemClock.elapsedRealtime()
        val reuse=screen=="player" && player!=null && playerView!=null && !recovering && !playError
        library.setWatched(data.series.id,false)
        val selectedIndex=index.coerceIn(0,data.episodes.lastIndex)
        val targetId=data.episodes[selectedIndex]
        val claimedQueued=if(position==0L && !recovering && queuedEpisodeId==targetId) queuedVideo.also { queuedVideo=null } else null
        val claimedQueuedHttp=if(claimedQueued!=null) queuedHttp.also { queuedHttp=null; queuedEpisodeId="" } else null
        val prefetched=claimedQueued ?: if(position==0L && !recovering) preparedNext.take("$targetId:${library.maxQuality}") else null
        val claimedHttp=claimedQueuedHttp ?: if(prefetched!=null) prefetchHttp.also { prefetchHttp=null } else null
        saveProgress(); library.flush(); invalidatePage(); favoriteMonitor.stop(); releaseCatalogViews()
        if(reuse) {
            cancelRecovery(); cancelPrefetch(); clearQueuedMedia(); tvTools.close()
            danmakuJob?.cancel(true); danmakuJob=null; danmakuOverlay?.clearTimeline()
            episodePanel?.dismiss(); episodePanel=null; speedDialog?.dismiss(); speedDialog=null
            playerListener?.let { player?.removeListener(it) }; playerListener=null
            player?.stop(); player?.clearMediaItems()
            video?.close(); video=null; closeTransport(playbackHttp); playbackHttp=null
            main.removeCallbacks(hideHud); main.removeCallbacks(seekRunnable); pendingSeek=null
        } else releasePlayer()
        artwork.cancelPage(clearMemory=true)
        playbackHttp=claimedHttp; video=prefetched
        var firstReady=true; var firstFrame=true
        if(!recovering) recovery.reset()
        autoRecovery=false; readySince=0; startPosition=position.coerceAtLeast(0); requestedAutoplay=autoplay
        if(autoplay) sleepStopped=false
        screen="player"; episodeIndex=selectedIndex; group=episodeIndex/20
        panel=false; playError=false; playbackReady=false; quality=""; pausedForLifecycle=!autoplay
        player?.playWhenReady=requestedAutoplay
        prefetchAttempts=0; prefetchAttemptAt=0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if(!reuse) {
            root.removeAllViews(); root.setBackgroundColor(Color.BLACK)
            val view=PlayerView(this).apply {
                useController=false; resizeMode=frameResizeMode(); isFocusable=false
                setKeepContentOnPlayerReset(true); setShutterBackgroundColor(Color.BLACK)
                setShowBuffering(if(library.seamlessNext) PlayerView.SHOW_BUFFERING_NEVER else PlayerView.SHOW_BUFFERING_ALWAYS)
            }
            installPlayerTouchControls(view)
            playerView=view; root.addView(view,FrameLayout.LayoutParams(-1,-1))
            val dm=DanmakuOverlayView(this).apply { setDanmakuEnabled(library.danmakuEnabled) }
            danmakuOverlay=dm
            root.addView(dm,FrameLayout.LayoutParams(-1,(resources.displayMetrics.heightPixels*0.28f).toInt(),Gravity.TOP))
            hud=column().apply {
                isClickable=true
                setPadding(dp(widthDp()*.05f),dp(22),dp(widthDp()*.05f),(resources.displayMetrics.heightPixels*.04f).toInt())
                background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(Color.TRANSPARENT,Color.argb(242,11,15,21)))
            }
            playbackTitle=text("",22f).apply { maxLines=1; ellipsize=TextUtils.TruncateAt.END; setTypeface(null,Typeface.BOLD) }; hud.addView(playbackTitle)
            playbackText=text("",15f,muted).apply { setPadding(0,dp(8),0,dp(8)) }; hud.addView(playbackText)
            progressBar=SeekBar(this).apply {
                max=1000
                progressTintList=android.content.res.ColorStateList.valueOf(accent)
                thumbTintList=android.content.res.ColorStateList.valueOf(accent)
                progressBackgroundTintList=android.content.res.ColorStateList.valueOf(surface)
                setPadding(dp(8),dp(10),dp(8),dp(10))
                setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {
                        userSeeking=true
                        main.removeCallbacks(hideHud)
                    }
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if(!fromUser) return
                        val p=player ?: return
                        val duration=p.duration.coerceAtLeast(0)
                        if(duration<=0) return
                        val target=(duration*progress.toLong()/1000L).coerceIn(0,(duration-500).coerceAtLeast(0))
                        pendingSeek=target
                        playbackText.text="跳转至  ·  ${formatTime(target)} / ${formatTime(duration)}"
                        main.removeCallbacks(hideHud)
                    }
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {
                        userSeeking=false
                        val target=pendingSeek
                        pendingSeek=null
                        if(target!=null) seekTo(target)
                        else showHud()
                    }
                })
            }
            hud.addView(progressBar,lp(-1,dp(34)))
            hud.addView(text("轻触显示/收起控制  ·  双击左右快退/快进  ·  左右滑动调进度  ·  确认暂停  ·  ↓选集",12f,muted).apply { setPadding(0,dp(4),0,0) })
            controls=column().apply { setPadding(0,dp(10),0,0); visibility=View.GONE }; hud.addView(controls)
            root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled=false; addView(hud) },FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        } else {
            playerView?.setShowBuffering(if(library.seamlessNext) PlayerView.SHOW_BUFFERING_NEVER else PlayerView.SHOW_BUFFERING_ALWAYS)
            danmakuOverlay?.setDanmakuEnabled(library.danmakuEnabled)
        }
        main.removeCallbacks(danmakuTick); main.post(danmakuTick)
        playbackTitle.text="${data.series.title}  ·  第 ${episodeIndex+1} 集"
        playbackText.text="正在获取播放地址…"; progressBar.progress=0; progressBar.visibility=View.VISIBLE; hidePlaybackOverlay()
        controls.removeAllViews(); controls.visibility=View.GONE; transportPlay=null; sleepButton=null
        syncMediaSession()
        val requestedId=data.episodes[episodeIndex]; val maxQuality=library.maxQuality; val ticket=generation
        requestDanmakuForEpisode(requestedId, position.coerceAtLeast(0), ticket)
        work({
            if (prefetched != null) {
                android.util.Log.i("HongguoTV","playEpisode using prefetched stream for episode=${episodeIndex+1} id=$requestedId")
                prefetched.prepare()
            } else {
                if(!library.deviceRegistered()) registerDeviceOnce()
                android.util.Log.i("HongguoTV","playEpisode work starting for episode=${episodeIndex+1} id=$requestedId")
                val streamInfo = repository.stream(requestedId, maxQuality)
                android.util.Log.i("HongguoTV","playEpisode stream acquired: url=${streamInfo.url} quality=${streamInfo.quality}")
                val remote = RemoteVideo(repository.http, streamInfo).prepare()
                android.util.Log.i("HongguoTV","playEpisode remote prepared: total=${remote.total}")
                remote
            }
        }, { remote ->
            video=remote; quality=remote.info.quality
            if(remote.info.width>0 && remote.info.height>0) {
                SeriesMediaTrait.recordVideoDimension(data.series.id,remote.info.width,remote.info.height)
            }
            val p=player ?: run {
                val load=DefaultLoadControl.Builder().setBufferDurationsMs(15000,30000,500,1000).setTargetBufferBytes(12*1024*1024).build()
                val renderers=androidx.media3.exoplayer.DefaultRenderersFactory(this).setEnableDecoderFallback(true)
                ExoPlayer.Builder(this,renderers).setLoadControl(load).build().also {
                    player=it; playerView?.player=it
                    it.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
                    it.setHandleAudioBecomingNoisy(true)
                }
            }
            p.setPlaybackSpeed(library.playbackSpeed)
            var currentMediaId=requestedId
            val listener=object: Player.Listener {
                private fun active()=player===p && generation==ticket && p.currentMediaItem?.mediaId==currentMediaId
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    val d=detail ?: return
                    if(player!==p || generation!=ticket) return
                    if(mediaItem!=null && episodeIndex<d.episodes.lastIndex && mediaItem.mediaId==d.episodes[episodeIndex+1]) {
                        val nextIndex=episodeIndex+1
                        android.util.Log.i("HongguoTV","Seamless transition triggered to episode ${nextIndex+1}")
                        saveProgress(true)
                        if(sleepTimer.episodeEnded()) { stopForSleep(); return }
                        episodeIndex=nextIndex
                        currentMediaId=mediaItem.mediaId
                        group=episodeIndex/20
                        library.setWatched(d.series.id,false)
                        val oldVideo=video
                        val oldHttp=playbackHttp
                        video=queuedVideo
                        playbackHttp=queuedHttp
                        queuedVideo=null
                        queuedHttp=null
                        queuedEpisodeId=""
                        quality=video?.info?.quality.orEmpty()
                        if(p.mediaItemCount>1) p.removeMediaItem(0)
                        if(oldVideo!=null) networkCleanup.execute { oldVideo.close() }
                        closeTransport(oldHttp)
                        playbackReady=p.playbackState==Player.STATE_READY
                        playbackTitle.text="${d.series.title}  ·  第 ${episodeIndex+1} 集"
                        if(hud.visibility==View.VISIBLE) updatePlaybackText() else hidePlaybackOverlay()
                        syncMediaSession()
                        prefetchAttempts=0
                        prefetchAttemptAt=0
                        readySince=android.os.SystemClock.elapsedRealtime()
                        firstReady=false
                        firstFrame=true
                        danmakuOverlay?.clearTimeline()
                        requestDanmakuForEpisode(currentMediaId, 0L, ticket)
                    }
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if(!active()) return
                    if(state==Player.STATE_READY) {
                        if(!p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                            playerFailure(PlaybackException("资源没有可解码的视频轨道",null,PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
                            return
                        }
                        playbackReady=true
                        if(firstReady) { firstReady=false; readySince=android.os.SystemClock.elapsedRealtime(); android.util.Log.i("HongguoTV","Playback ready episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${readySince-playbackStarted}") }
                        if(hud.visibility==View.VISIBLE) updatePlaybackText()
                    }
                    syncMediaSession()
                    if(state==Player.STATE_ENDED) {
                        saveProgress(true)
                        if(sleepTimer.episodeEnded()) stopForSleep()
                        else if(foreground && requestedAutoplay && !pausedForLifecycle && library.autoNext && episodeIndex<data.episodes.lastIndex) playEpisode(episodeIndex+1)
                        else { requestedAutoplay=false; p.pause(); playbackText.text="本集已结束"; showPanel() }
                    }
                }
                override fun onRenderedFirstFrame() {
                    if(active() && firstFrame) {
                        firstFrame=false
                        android.util.Log.i("HongguoTV","Playback first frame episode=${episodeIndex+1} preloaded=${prefetched!=null} reused=$reuse elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}")
                    }
                }
                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    if(active() && videoSize.width>0 && videoSize.height>0) {
                        SeriesMediaTrait.recordVideoDimension(data.series.id,videoSize.width,videoSize.height)
                    }
                }
                override fun onIsPlayingChanged(playing: Boolean) { if(active()) { if(hud.visibility==View.VISIBLE) showHud(); syncMediaSession() } }
                override fun onPlaybackParametersChanged(parameters: PlaybackParameters) { if(active()) syncMediaSession() }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,newPosition: Player.PositionInfo,reason: Int) { if(active()) syncMediaSession() }
                override fun onPlayerError(error: PlaybackException) { if(active()) playerFailure(error) }
            }
            playerListener=listener; p.addListener(listener)
            val source=episodeMediaSource(remote,requestedId)
            p.setMediaSource(source); p.seekTo(position.coerceAtLeast(0)); p.prepare(); p.playWhenReady=foreground && requestedAutoplay && !pausedForLifecycle && episodePanel==null
        }, { problem ->
            android.util.Log.e("HongguoTV","playEpisode work error for episode=${episodeIndex+1}: ${problem.javaClass.name}: ${problem.message}", problem)
            playerFailure(problem)
        })
    }
    private fun episodeMediaSource(remote: RemoteVideo,id: String): androidx.media3.exoplayer.source.MediaSource {
        if(remote.info.hls) {
            val http=DefaultHttpDataSource.Factory().setUserAgent(remote.info.userAgent)
                .setDefaultRequestProperties(mapOf("Referer" to remote.info.referer))
                .setConnectTimeoutMs(15_000).setReadTimeoutMs(30_000)
            return HlsMediaSource.Factory(http).createMediaSource(
                MediaItem.Builder().setMediaId(id).setUri(remote.info.url).setMimeType(MimeTypes.APPLICATION_M3U8).build())
        }
        return ProgressiveMediaSource.Factory { VideoDataSource(remote) }.createMediaSource(
            MediaItem.Builder().setMediaId(id).setUri("hongguotv://episode/$id").setMimeType(MimeTypes.VIDEO_MP4).build())
    }
    private fun closeTransport(http: okhttp3.OkHttpClient?) {
        if(http==null) return
        // Closing an idle TLS connection can write close_notify; keep it off the UI thread.
        networkCleanup.execute { http.dispatcher.cancelAll(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown() }
    }
    private fun clearQueuedMedia() {
        val oldVideo=queuedVideo; queuedVideo=null
        val oldHttp=queuedHttp; queuedHttp=null
        queuedEpisodeId=""
        if(oldVideo!=null) networkCleanup.execute { oldVideo.close() }
        closeTransport(oldHttp)
    }
    private fun cancelPrefetch() {
        prefetchScope?.cancel(); prefetchScope=null
        preparedNext.clear(); prefetchJob?.cancel(true); prefetchJob=null
        closeTransport(prefetchHttp); prefetchHttp=null; prefetchedFor=""
    }
    private fun enqueueSeamlessNext(id: String, key: String) {
        val p=player ?: return; val data=detail ?: return
        if(!foreground || screen!="player" || playError || episodeIndex>=data.episodes.lastIndex) return
        if(data.episodes[episodeIndex+1]!=id || p.mediaItemCount>1) return
        val claimedVideo=preparedNext.take(key) ?: return
        val claimedHttp=prefetchHttp.also { prefetchHttp=null }
        clearQueuedMedia()
        queuedVideo=claimedVideo
        queuedHttp=claimedHttp
        queuedEpisodeId=id
        val source=episodeMediaSource(claimedVideo,id)
        p.addMediaSource(source)
        android.util.Log.i("HongguoTV","Seamless next episode added to player playlist: $id")
    }
    private fun maybePrefetch() {
        val p=player ?: return; val data=detail ?: return
        if(!foreground || !p.isPlaying || !library.autoNext || playError || sleepStopped || episodeIndex>=data.episodes.lastIndex) return
        val shouldPrefetch=if(library.seamlessNext) true else PrefetchPolicy.nearEnd(p.currentPosition,p.duration,p.playbackParameters.speed)
        if(!shouldPrefetch) return
        val id=data.episodes[episodeIndex+1]; val quality=library.maxQuality; val key="$id:$quality"
        if(preparedNext.isFresh(key) || prefetchJob?.isDone==false || (library.seamlessNext && queuedEpisodeId==id && p.mediaItemCount>1)) return
        val now=android.os.SystemClock.elapsedRealtime()
        if(readySince==0L || now-readySince<3000 || p.bufferedPosition-p.currentPosition<5000) return
        if(prefetchAttempts>=3 || (prefetchAttempts>0 && now-prefetchAttemptAt<15_000) || connectivity.isActiveNetworkMetered || !networkAvailable()) return
        cancelPrefetch(); prefetchedFor=key; prefetchAttemptAt=now; prefetchAttempts++
        val ticket=preparedNext.begin(key)
        val http=okhttp3.OkHttpClient.Builder().connectTimeout(8,java.util.concurrent.TimeUnit.SECONDS).readTimeout(15,java.util.concurrent.TimeUnit.SECONDS).callTimeout(20,java.util.concurrent.TimeUnit.SECONDS).build()
        val source=ContentRepository(http); prefetchHttp=http
        source.inheritDevice(repository)
        source.onDeviceRegistered = { registered ->
            repository.inheritDevice(source)
            library.saveDeviceIdentity(registered.deviceId, registered.installId, registered.cookies)
        }
        val scope=RequestScope(); prefetchScope=scope
        prefetchJob=prefetchWorker.submit {
            var remote: RemoteVideo?=null
            try {
                val prepared=scope.run {
                    RemoteVideo(http,source.stream(id,quality)).also { remote=it; it.warm() }
                }
                if(preparedNext.complete(ticket,key,prepared)) {
                    android.util.Log.i("HongguoTV","Next episode prepared near end")
                    if(library.seamlessNext) {
                        main.post {
                            if(foreground && screen=="player" && !isDestroyed) {
                                enqueueSeamlessNext(id,key)
                            }
                        }
                    }
                }
            } catch(_: Exception) { remote?.close() }
        }
    }
    private fun networkAvailable(): Boolean = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
    private fun currentPosition(): Long = pendingSeek ?: player?.currentPosition?.takeIf { playbackReady } ?: startPosition
    private fun cancelRecovery() { main.removeCallbacks(retryRunnable); retryPending=false; autoRecovery=false }
    private fun scheduleRecovery() {
        if(!foreground || !playError || !autoRecovery || retryPending) return
        if(!recovery.remaining) { autoRecovery=false; playbackText.text="已自动重试 3 次，仍无法播放。可手动重试或切换清晰度。"; return }
        if(!networkAvailable()) { playbackText.text="网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}"; return }
        val delay=recovery.delayMillis ?: return
        playbackText.text="${if(retryAutoplay) "准备恢复播放" else "准备恢复暂停位置"} · ${delay/1000f} 秒后重试 ${recovery.attempts+1}/3 · ${formatTime(retryPosition)}"
        retryPending=true; main.postDelayed(retryRunnable,delay)
    }
    private fun playerFailure(problem: Throwable) {
        retryPosition=currentPosition().coerceAtLeast(0); retryAutoplay=requestedAutoplay && !sleepStopped
        saveProgress(); cancelRecovery(); cancelPrefetch(); clearQueuedMedia()
        playError=true; player?.pause(); progressBar.visibility=View.GONE; hud.visibility=View.VISIBLE; controls.removeAllViews(); controls.visibility=View.VISIBLE; panel=true
        val incompatibleCodec=problem is java.io.IOException && problem.message?.contains("没有电视可播放的清晰度")==true
        val decoding=(problem is PlaybackException && problem.errorCode in 3000..4999) || incompatibleCodec
        val retryable=if(problem is PlaybackException) problem.errorCode in 2000..2999 || problem.errorCode==PlaybackException.ERROR_CODE_TIMEOUT else (problem is java.io.IOException && !incompatibleCodec)
        playbackText.text=if(decoding) "电视无法解码当前视频，可尝试更低清晰度或选择其他剧集。" else "播放失败，可重试或切换清晰度。"
        val actions=row(); controls.addView(actions)
        addButton(actions,"立即重试") { playEpisode(episodeIndex,retryPosition,retryAutoplay) }.requestFocus()
        addButton(actions,"尝试 720P") { library.maxQuality=720; playEpisode(episodeIndex,retryPosition,retryAutoplay) }
        addButton(actions,"返回选集") { returnToDetail(true) }
        if(retryable && !sleepStopped) {
            addButton(controls,"停止自动重试") { cancelRecovery(); playbackText.text="自动重试已停止，观看位置已保留。" }
            autoRecovery=true; scheduleRecovery()
        }
        android.util.Log.e("HongguoTV","Playback failure: ${problem.javaClass.name}: ${problem.message}"+(if(problem is PlaybackException) " code=${problem.errorCodeName}" else ""), problem)
    }
    private fun hidePlaybackOverlay() {
        main.removeCallbacks(hideHud)
        panel=false; controls.visibility=View.GONE; controls.clearFocus(); hud.visibility=View.GONE
    }
    private fun installPlayerTouchControls(view: PlayerView) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val dragThreshold = touchSlop * 1.6f
        val audio = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        val maxVolume = audio?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 1

        fun resetTouchState() {
            touchDragging = false
            touchMode = 0
            touchPointerId = MotionEvent.INVALID_POINTER_ID
            touchDragTarget = -1L
        }

        val detector = GestureDetector(this, object: GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (screen != "player" || playError || touchMode != 0) return false
                if (hud.visibility == View.VISIBLE) hidePlaybackOverlay() else showPanel()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (screen != "player" || playError) return false
                val w = view.width.coerceAtLeast(1)
                when {
                    e.x < w * 0.33f -> {
                        seek(-1, 0)
                        hud.visibility = View.VISIBLE
                        playbackText.text = UiText.t("快退 10 秒", "快退 10 秒")
                        main.removeCallbacks(hideHud)
                        main.postDelayed(hideHud, 3500L)
                    }
                    e.x > w * 0.67f -> {
                        seek(1, 0)
                        hud.visibility = View.VISIBLE
                        playbackText.text = UiText.t("快進 10 秒", "快进 10 秒")
                        main.removeCallbacks(hideHud)
                        main.postDelayed(hideHud, 3500L)
                    }
                    else -> {
                        togglePlayback()
                        showHud()
                    }
                }
                return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (screen != "player" || playError || e1 == null || touchMode != 0) return false
                val dy = e2.y - e1.y
                val dx = e2.x - e1.x
                if (kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.5f && dy < -dp(64) && velocityY < -480f) {
                    showEpisodePanel(hud)
                    return true
                }
                return false
            }
        })

        view.setOnTouchListener { v, event ->
            if (screen != "player" || playError) return@setOnTouchListener false

            // 多指觸控保護：避免誤觸導致進度條亂跳
            if (event.pointerCount > 1) {
                if (touchDragging) {
                    resetTouchState()
                    updatePlaybackText()
                    showHud()
                }
                return@setOnTouchListener true
            }

            val p = player
            val duration = p?.duration?.coerceAtLeast(0L) ?: 0L

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 先記錄起點座標與狀態，避免被 GestureDetector.onDown() 吞掉事件
                    resetTouchState()
                    touchPointerId = event.getPointerId(0)
                    touchDragStartX = event.x
                    touchDragStartY = event.y
                    touchDragStartPos = currentPosition()
                    touchStartVolume = audio?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: 0
                    val currentBright = window.attributes.screenBrightness
                    touchStartBrightness = if (currentBright in 0.0f..1.0f) currentBright else 0.5f
                    detector.onTouchEvent(event)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (touchPointerId == MotionEvent.INVALID_POINTER_ID || event.findPointerIndex(touchPointerId) < 0) {
                        return@setOnTouchListener true
                    }
                    val idx = event.findPointerIndex(touchPointerId)
                    val dx = event.getX(idx) - touchDragStartX
                    val dy = event.getY(idx) - touchDragStartY
                    val absDx = kotlin.math.abs(dx)
                    val absDy = kotlin.math.abs(dy)

                    if (touchMode == 0) {
                        detector.onTouchEvent(event)
                        if (absDx > dragThreshold && absDx > absDy * 1.25f && playbackReady && duration > 0) {
                            touchMode = 1
                            touchDragging = true
                            hud.visibility = View.VISIBLE
                            main.removeCallbacks(hideHud)
                        } else if (absDy > dragThreshold && absDy > absDx * 1.25f) {
                            val w = v.width.coerceAtLeast(1)
                            touchMode = if (touchDragStartX < w * 0.45f) 3 else 2
                            touchDragging = true
                            hud.visibility = View.VISIBLE
                            main.removeCallbacks(hideHud)
                        }
                    } else {
                        when (touchMode) {
                            1 -> if (duration > 0) {
                                val width = v.width.coerceAtLeast(1).toFloat()
                                val spanMs = duration.coerceIn(60_000L, 180_000L).toFloat()
                                val deltaMs = (dx / width * spanMs).toLong()
                                val target = (touchDragStartPos + deltaMs).coerceIn(0L, (duration - 500L).coerceAtLeast(0L))
                                touchDragTarget = target
                                val diffSec = (target - touchDragStartPos) / 1000L
                                val sign = if (diffSec >= 0) "+" else ""
                                val actionLabel = if (diffSec >= 0) UiText.t("快進", "快进") else UiText.t("快退", "快退")
                                playbackText.text = "$actionLabel $sign${diffSec} 秒  ·  ${formatTime(target)} / ${formatTime(duration)}"
                                progressBar.progress = (target * 1000 / duration).toInt().coerceIn(0, 1000)
                                main.removeCallbacks(hideHud)
                            }
                            2 -> if (audio != null) {
                                val height = v.height.coerceAtLeast(1).toFloat()
                                val ratio = (-dy / (height * 0.65f))
                                val nextVol = (touchStartVolume + ratio * maxVolume).toInt().coerceIn(0, maxVolume)
                                audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, nextVol, 0)
                                val pct = (nextVol * 100 / maxVolume)
                                playbackText.text = "${UiText.t("音量", "音量")} $pct%"
                                main.removeCallbacks(hideHud)
                            }
                            3 -> {
                                val height = v.height.coerceAtLeast(1).toFloat()
                                val ratio = (-dy / (height * 0.65f))
                                val nextBright = (touchStartBrightness + ratio).coerceIn(0.05f, 1.0f)
                                val lp = window.attributes
                                lp.screenBrightness = nextBright
                                window.attributes = lp
                                val pct = (nextBright * 100).toInt()
                                playbackText.text = "${UiText.t("亮度", "亮度")} $pct%"
                                main.removeCallbacks(hideHud)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val finishedMode = touchMode
                    val target = touchDragTarget
                    if (finishedMode == 0) {
                        detector.onTouchEvent(event)
                    }
                    resetTouchState()
                    if (finishedMode == 1 && target >= 0L) {
                        seekTo(target)
                    }
                    if (finishedMode != 0) {
                        updatePlaybackText()
                        showHud()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    // 系統中斷手勢時取消本次拖曳，不誤觸跳轉
                    val wasDragging = touchDragging
                    resetTouchState()
                    if (wasDragging) {
                        updatePlaybackText()
                        showHud()
                    }
                    true
                }
                else -> false
            }
        }
    }
    private fun showHud() {
        if(screen!="player") return
        hud.visibility=View.VISIBLE; updatePlaybackText(); main.removeCallbacks(hideHud)
        if(!playError && !userSeeking && !touchDragging && player?.isPlaying==true) {
            main.postDelayed(hideHud, if(panel) 8000L else 4500L)
        }
    }
    private fun updatePlaybackText() {
        transportPlay?.text=if(player?.playWhenReady==true) "暂停" else "播放"
        sleepButton?.text="定时 ${sleepTimer.label()}"
        if(screen!="player" || playError || userSeeking || touchDragging) return
        if(sleepStopped) { playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"; return }
        if(!playbackReady) { playbackText.text=(if(!requestedAutoplay) "准备后保持暂停 · " else "")+if(video==null) "正在获取播放地址…" else "正在缓冲…"; return }
        val p=player ?: return
        val duration=p.duration.coerceAtLeast(0); val position=pendingSeek ?: p.currentPosition
        val state=when { p.playbackState==Player.STATE_BUFFERING -> "缓冲中"; p.playbackState==Player.STATE_ENDED -> "本集已结束"; !p.playWhenReady -> "已暂停"; else -> "正在播放" }
        playbackText.text="$state  ·  ${formatTime(position)} / ${formatTime(duration)}  ·  $quality  ·  ${PlaybackSpeed.label(p.playbackParameters.speed)}"+(if(sleepTimer.active) "  ·  定时 ${sleepTimer.label()}" else "")
        progressBar.progress=if(duration>0) (position*1000/duration).toInt().coerceIn(0,1000) else 0
    }
    private fun requestPlayback(play: Boolean) {
        requestedAutoplay=play; pausedForLifecycle=!play
        if(play) sleepStopped=false
        if(!play) { player?.pause(); retryAutoplay=false; saveProgress() }
        else if(playError) { playEpisode(episodeIndex,retryPosition,true); return }
        else if(episodePanel==null) { if(player?.playbackState==Player.STATE_ENDED) player?.seekTo(0); player?.play() }
        if(!play) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showHud(); updatePlaybackText(); syncMediaSession(); if(panel && episodePanel==null) showPanel()
    }
    private fun togglePlayback()=requestPlayback(!(if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay))
    private fun seekTo(position: Long) {
        val p=player ?: return; if(!playbackReady || p.duration<=0) return
        main.removeCallbacks(seekRunnable); pendingSeek=null
        p.seekTo(position.coerceIn(0,(p.duration-500).coerceAtLeast(0))); updatePlaybackText(); syncMediaSession(); showHud()
    }
    private fun skipEpisode(direction: Int) {
        if(!foreground || screen!="player") return
        val count=detail?.episodes?.size ?: return
        val target=episodeIndex+direction
        if(target in 0 until count) {
            val p=player
            if(direction==1 && library.seamlessNext && p!=null && p.mediaItemCount>1) {
                p.seekToNextMediaItem()
            } else {
                playEpisode(target)
            }
        }
    }
    private fun syncMediaSession() {
        if(!foreground || screen!="player") { mediaSession.deactivate(); return }
        val data=detail ?: return; val p=player
        val state=when {
            playError -> android.media.session.PlaybackState.STATE_ERROR
            sleepStopped || !requestedAutoplay || (p!=null && !p.playWhenReady) -> android.media.session.PlaybackState.STATE_PAUSED
            p==null || !playbackReady || p.playbackState==Player.STATE_BUFFERING -> android.media.session.PlaybackState.STATE_BUFFERING
            p.playbackState==Player.STATE_ENDED -> android.media.session.PlaybackState.STATE_STOPPED
            p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
            else -> android.media.session.PlaybackState.STATE_PAUSED
        }
        mediaSession.update(data.series.title,episodeIndex,p?.duration?.coerceAtLeast(0) ?: 0,currentPosition(),library.playbackSpeed,state,episodeIndex>0,episodeIndex<data.episodes.lastIndex)
    }
    private fun stopForSleep() {
        sleepStopped=true; requestedAutoplay=false; retryAutoplay=false; pausedForLifecycle=true
        cancelRecovery(); player?.pause(); saveProgress()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"
        showHud(); if(!playError && episodePanel==null) showPanel(); syncMediaSession()
        Toast.makeText(this,"定时停止已生效",Toast.LENGTH_LONG).show()
    }
    private fun showSleepPicker(anchor: TextView) {
        val labels=listOf("关闭定时停止","15 分钟后","30 分钟后","60 分钟后","90 分钟后","本集播完","再播完 3 集","再播完 5 集")
        tvTools.choose("定时停止 · ${sleepTimer.label()}",labels,anchor,{ choice ->
            when(choice) { 0 -> sleepTimer.cancel(); in 1..4 -> sleepTimer.afterMinutes(listOf(15,30,60,90)[choice-1]); else -> sleepTimer.afterEpisodes(listOf(1,3,5)[choice-5]) }
            if(anchor.tag!="playback-settings") anchor.text="定时 ${sleepTimer.label()}"; updatePlaybackText(); showHud()
        })
    }
    private fun frameResizeMode()=when(library.frameMode) {
        VideoFrameMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
    private fun showFramePicker(anchor: TextView,inPlayer: Boolean) {
        tvTools.choose("全局画面模式",listOf("完整画面 · 保留比例与全部内容","等比铺满 · 会裁掉部分画面与字幕","拉伸铺满 · 画面比例会改变"),anchor,{ index ->
            library.frameMode=VideoFrameMode.entries[index]; playerView?.resizeMode=frameResizeMode()
            if(anchor.tag=="settings-pill") anchor.text="${library.frameMode.label} ›"
            else if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "画面 " else "画面模式  ·  ")+library.frameMode.label
        })
    }
    private fun seek(direction: Int,repeat: Int) {
        val p=player ?: return; if(!playbackReady) return
        val duration=p.duration; if(duration<=0) return
        val step=if(repeat>4) 30000 else 10000
        pendingSeek=((pendingSeek ?: p.currentPosition)+direction*step).coerceIn(0,(duration-500).coerceAtLeast(0))
        main.removeCallbacks(seekRunnable); main.postDelayed(seekRunnable,250); updatePlaybackText(); showHud()
    }
    private fun showPanel() {
        if(playError) return
        panel=true; showHud(); controls.visibility=View.VISIBLE; controls.removeAllViews()
        playerSeasonButton=null
        val transport=row(); controls.addView(transport)
        addButton(transport,"‹ 返回") { returnToDetail() }.apply { minHeight=dp(46); setPadding(dp(16),dp(10),dp(16),dp(10)) }
        val play=addButton(transport,if(player?.playWhenReady==true) "暂停" else "播放") { togglePlayback() }.apply { minHeight=dp(46); setPadding(dp(18),dp(10),dp(18),dp(10)) }.also { transportPlay=it }
        addButton(transport,"快退 10s") { seek(-1,0) }.apply { minHeight=dp(46); setPadding(dp(14),dp(10),dp(14),dp(10)) }
        addButton(transport,"快进 10s") { seek(1,0) }.apply { minHeight=dp(46); setPadding(dp(14),dp(10),dp(14),dp(10)) }
        addButton(transport,"上一集") { skipEpisode(-1) }.apply { minHeight=dp(46); isEnabled=episodeIndex>0; isFocusable=episodeIndex>0; alpha=if(episodeIndex>0) 1f else .4f }
        addButton(transport,"下一集") { skipEpisode(1) }.apply { minHeight=dp(46); val enabled=episodeIndex<(detail?.episodes?.lastIndex ?: 0); isEnabled=enabled; isFocusable=enabled; alpha=if(enabled) 1f else .4f }
        val options=row().apply { setPadding(0,dp(10),0,0) }; controls.addView(options)
        lateinit var episodes: TextView
        episodes=addButton(options,"选集") { showEpisodePanel(episodes) }.apply { minHeight=dp(46) }
        lateinit var seasonBtn: TextView
        seasonBtn=addButton(options,if(detailSeasons.size>1) "选季（共 ${detailSeasons.size} 季）" else "选季") { showSeasonPicker(seasonBtn) }.apply {
            minHeight=dp(46)
            visibility=if(detailSeasons.size>1) View.VISIBLE else View.GONE
        }
        playerSeasonButton=seasonBtn
        lateinit var dmBtn: TextView
        dmBtn=addButton(options,"弹幕：${if(library.danmakuEnabled) "开" else "关"}",library.danmakuEnabled) {
            library.danmakuEnabled=!library.danmakuEnabled
            dmBtn.text="弹幕：${if(library.danmakuEnabled) "开" else "关"}"
            danmakuOverlay?.setDanmakuEnabled(library.danmakuEnabled)
            if(library.danmakuEnabled) {
                val epId=detail?.episodes?.getOrNull(episodeIndex).orEmpty()
                if(epId.isNotEmpty()) requestDanmakuForEpisode(epId, currentPosition(), generation, notifyResult = true)
            } else {
                Toast.makeText(this,"弹幕已关闭",Toast.LENGTH_SHORT).show()
            }
            showHud()
        }.apply { minHeight=dp(46) }
        lateinit var more: TextView
        more=addButton(options,"播放设置") {
            tvTools.choose("播放设置",listOf("倍速 ${PlaybackSpeed.label(library.playbackSpeed)}","清晰度 ${library.maxQuality}P","画面 ${library.frameMode.label}","弹幕 ${if(library.danmakuEnabled) "开启" else "关闭"}","无缝换集 ${if(library.seamlessNext) "开启" else "关闭"}","定时 ${sleepTimer.label()}","从头播放"),more,{ choice ->
                main.post {
                    if(screen=="player" && more.isAttachedToWindow) when(choice) {
                        0 -> showSpeedPicker(more)
                        1 -> showQualityPicker(more,true)
                        2 -> showFramePicker(more,true)
                        3 -> {
                            library.danmakuEnabled=!library.danmakuEnabled
                            danmakuOverlay?.setDanmakuEnabled(library.danmakuEnabled)
                            if(library.danmakuEnabled) {
                                val epId=detail?.episodes?.getOrNull(episodeIndex).orEmpty()
                                if(epId.isNotEmpty()) requestDanmakuForEpisode(epId, currentPosition(), generation, notifyResult = true)
                            } else {
                                Toast.makeText(this,"弹幕已关闭",Toast.LENGTH_SHORT).show()
                            }
                        }
                        4 -> {
                            library.seamlessNext=!library.seamlessNext
                            playerView?.setShowBuffering(if(library.seamlessNext) PlayerView.SHOW_BUFFERING_NEVER else PlayerView.SHOW_BUFFERING_ALWAYS)
                            if(!library.seamlessNext) {
                                player?.let { p -> if(p.mediaItemCount>1) p.removeMediaItem(1) }
                                clearQueuedMedia()
                            } else {
                                maybePrefetch()
                            }
                            Toast.makeText(this,"无缝换集已${if(library.seamlessNext) "开启" else "关闭"}",Toast.LENGTH_SHORT).show()
                        }
                        5 -> showSleepPicker(more)
                        6 -> { seekTo(0); hidePanel() }
                    }
                }
            })
        }.apply { tag="playback-settings"; minHeight=dp(46) }
        play.requestFocus()
    }
    private fun showSpeedPicker(anchor: TextView,inPlayer: Boolean=true) {
        if(speedDialog!=null) return
        val speeds=PlaybackSpeed.options
        val selected=speeds.indexOf(library.playbackSpeed)
        val dialog=AlertDialog.Builder(this).setTitle("全局默认倍速")
            .setSingleChoiceItems(speeds.map(PlaybackSpeed::label).toTypedArray(),selected) { popup,index ->
                library.playbackSpeed=speeds[index]
                if(inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
                if(anchor.tag=="settings-pill") anchor.text="${PlaybackSpeed.label(library.playbackSpeed)} ›"
                else if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "倍速 " else "默认倍速  ·  ")+PlaybackSpeed.label(library.playbackSpeed)
                if(inPlayer) updatePlaybackText()
                popup.dismiss()
            }.setNegativeButton("取消",null).create()
        speedDialog=dialog
        dialog.setOnDismissListener {
            speedDialog=null
            if(anchor.isAttachedToWindow) { anchor.requestFocus(); if(inPlayer) showHud() }
        }
        dialog.show(); dialog.listView.setSelection(selected); dialog.listView.requestFocus()
    }
    private fun showQualityPicker(anchor: TextView,inPlayer: Boolean) {
        val options=PlaybackQuality.options
        val dialog=AlertDialog.Builder(this).setTitle("全局默认清晰度")
            .setSingleChoiceItems(options.map { "${it}P" }.toTypedArray(),options.indexOf(library.maxQuality)) { popup,index ->
                val target=options[index]; val changed=library.maxQuality!=target
                library.maxQuality=target; popup.dismiss()
                if(anchor.tag=="settings-pill") anchor.text="${target}P ›"
                else if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "清晰度 " else "默认清晰度  ·  ")+"${target}P"
                if(inPlayer && changed) playEpisode(episodeIndex,currentPosition(),player?.playWhenReady ?: requestedAutoplay)
            }.setNegativeButton("取消",null).create()
        dialog.setOnDismissListener { if(anchor.isAttachedToWindow) anchor.requestFocus() }
        dialog.show()
    }
    private fun showSeasonPicker(anchor: View) {
        val data=detail ?: return
        if(detailSeasons.size<=1) return
        val baseTitle=SeriesSeasons.base(data.series.title)
        val labels=detailSeasons.map { s ->
            val isCurr=s.id==data.series.id
            "${SeriesSeasons.label(s.title,baseTitle)}  ·  ${s.title}"+(if(isCurr) "（当前播放）" else "")
        }
        tvTools.choose("切换季数 · ${baseTitle}",labels,anchor,{ idx ->
            val target=detailSeasons.getOrNull(idx) ?: return@choose
            if(target.id!=data.series.id) {
                sleepTimer.cancel(); sleepStopped=false; saveProgress(); library.flush(); invalidatePage(); releasePlayer()
                openDetail(target,resume=true,autoplay=true)
            }
        })
    }
    private fun showEpisodePanel(anchor: View) {
        val data=detail ?: return
        if(episodePanel!=null) return
        val ticket=generation
        val overlayWasVisible=hud.visibility==View.VISIBLE
        requestedAutoplay=player?.playWhenReady ?: requestedAutoplay
        player?.pause(); saveProgress()
        var resumeOnClose=true
        val next=EpisodePanel(this,data.episodes.size,episodeIndex,
            detailSeasons,data.series.id,SeriesSeasons.base(data.series.title),
            { current,view,located -> tvTools.episodePicker(data.episodes.size,current,view,located) },
            { selected ->
                if(selected==episodeIndex) episodePanel?.dismiss()
                else { resumeOnClose=false; episodePanel?.dismiss(); playEpisode(selected) }
            },
            { targetSeason ->
                if(targetSeason.id==data.series.id) episodePanel?.dismiss()
                else {
                    resumeOnClose=false; episodePanel?.dismiss()
                    sleepTimer.cancel(); sleepStopped=false; saveProgress(); library.flush(); invalidatePage(); releasePlayer()
                    openDetail(targetSeason,resume=true,autoplay=true)
                }
            },
            {
                episodePanel=null
                if(resumeOnClose && foreground && generation==ticket && screen=="player") {
                    if(requestedAutoplay && !sleepStopped && !pausedForLifecycle) player?.play()
                    if(anchor.isAttachedToWindow) anchor.requestFocus()
                    if(overlayWasVisible) showHud() else hidePlaybackOverlay()
                }
            })
        episodePanel=next; next.show()
    }
    private fun hidePanel() { if(playError) return; panel=false; controls.visibility=View.GONE; controls.clearFocus(); showHud() }
    private fun formatTime(millis: Long): String { val seconds=(millis.coerceAtLeast(0)/1000); return "%02d:%02d".format(seconds/60,seconds%60) }
    private fun saveProgress(completed: Boolean=false) {
        val p=player ?: return; val data=detail ?: return; if(!playbackReady || episodeIndex !in data.episodes.indices) return
        library.save(WatchProgress(data.series,data.episodes[episodeIndex],episodeIndex,p.currentPosition.coerceAtLeast(0),p.duration.coerceAtLeast(0),completed || p.playbackState==Player.STATE_ENDED,System.currentTimeMillis()))
    }
    private fun requestDanmakuForEpisode(videoId: String, initialPositionMs: Long, ticket: Int, notifyResult: Boolean = false) {
        val requestId = ++danmakuRequestId
        danmakuScope?.cancel(); danmakuScope=null
        danmakuJob?.cancel(true)
        danmakuJob = null
        if (!library.danmakuEnabled) return
        val seriesId = detail?.series?.id.orEmpty()
        val scope = RequestScope().also { danmakuScope=it }
        danmakuJob = danmakuWorker.submit {
            val items = runCatching { scope.run { repository.danmaku(videoId, seriesId) } }.getOrDefault(emptyList())
            main.post {
                if (!isDestroyed && generation == ticket && screen == "player" && library.danmakuEnabled
                    && requestId == danmakuRequestId && detail?.series?.id == seriesId
                    && detail?.episodes?.getOrNull(episodeIndex) == videoId) {
                    val pos = if (playbackReady) currentPosition().coerceAtLeast(0L) else initialPositionMs
                    danmakuOverlay?.loadTimeline(items, pos)
                    danmakuOverlay?.syncPlayback(pos, player?.isPlaying == true)
                    if (notifyResult) {
                        val msg = if (items.isNotEmpty()) "弹幕已开启（本集已加载 ${items.size} 条）" else "弹幕已开启（本集暂无弹幕）"
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun releasePlayer() {
        cancelRecovery(); cancelPrefetch(); clearQueuedMedia(); mediaSession.deactivate(); tvTools.close()
        ++danmakuRequestId; danmakuScope?.cancel(); danmakuScope=null
        danmakuJob?.cancel(true); danmakuJob=null
        main.removeCallbacks(danmakuTick)
        danmakuOverlay?.clearTimeline(); danmakuOverlay=null
        val wasForeground=foreground; foreground=false
        val oldPanel=episodePanel; episodePanel=null; oldPanel?.dismiss(); foreground=wasForeground
        speedDialog?.dismiss(); speedDialog=null
        main.removeCallbacks(hideHud); main.removeCallbacks(seekRunnable); pendingSeek=null
        playerListener?.let { player?.removeListener(it) }; playerListener=null
        video?.close(); video=null; playerView?.setOnTouchListener(null); playerView?.player=null; playerView=null; player?.release(); player=null; playbackReady=false; transportPlay=null; sleepButton=null; playerSeasonButton=null; userSeeking=false; touchDragging=false; touchMode=0; touchPointerId=MotionEvent.INVALID_POINTER_ID; touchDragTarget=-1L
        closeTransport(playbackHttp); playbackHttp=null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun returnToDetail(forceDetail: Boolean=false) {
        sleepTimer.cancel(); sleepStopped=false; saveProgress(); library.flush(); invalidatePage(); releasePlayer()
        if(directPlayback && !forceDetail) showCatalog() else { directPlayback=false; showDetail(true) }
    }
    private fun goBack() {
        if(!library.isLoaded) { finish(); return }
        when(screen) {
            "player" -> if(hud.visibility==View.VISIBLE && !playError) hidePlaybackOverlay() else returnToDetail()
            "detail" -> showCatalog()
            else -> if(collection!=null) { leaveCollection(); showCatalog() } else if(nav.any { it.hasFocus() }) { if(tab!=0) { switchTab(0); nav[0].requestFocus() } else finish() } else nav.getOrNull(tab)?.requestFocus()
        }
    }
    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed()=goBack()
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if(screen=="player") {
            val key=event.keyCode
            if(key==KeyEvent.KEYCODE_BACK) { if(event.action==KeyEvent.ACTION_UP) goBack(); return true }
            if(key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,KeyEvent.KEYCODE_MEDIA_PLAY,KeyEvent.KEYCODE_MEDIA_PAUSE,KeyEvent.KEYCODE_MEDIA_NEXT,KeyEvent.KEYCODE_MEDIA_PREVIOUS,KeyEvent.KEYCODE_MEDIA_STOP,KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,KeyEvent.KEYCODE_MEDIA_REWIND)) {
                if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) when(key) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                    KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1)
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1)
                    KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1,0)
                    KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1,0)
                    else -> togglePlayback()
                }
                return true
            }
            if(!panel) {
                if(key in listOf(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_MENU)) {
                    if(event.action==KeyEvent.ACTION_DOWN) when(key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> seek(-1,event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_RIGHT -> seek(1,event.repeatCount)
                        KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER -> if(event.repeatCount==0) togglePlayback()
                        KeyEvent.KEYCODE_DPAD_DOWN -> if(event.repeatCount==0) showEpisodePanel(hud)
                        KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_MENU -> if(event.repeatCount==0) showPanel()
                        else -> showHud()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if(!library.isLoaded) return
        when(screen) {
            "player" -> { val position=currentPosition(); val autoplay=player?.playWhenReady==true && !pausedForLifecycle; playEpisode(episodeIndex,position,autoplay) }
            "detail" -> if(detail!=null) showDetail(false)
            else -> showCatalog()
        }
    }
    override fun onResume() {
        super.onResume(); foreground=true; main.removeCallbacks(tick); main.post(tick)
        updater.resume()
        if(library.isLoaded) {
            if(initialCatalogPending) showCatalog(load=true)
            else if(restoreStoppedPage) {
                restoreStoppedPage=false
                when(screen) {
                    "player" -> playEpisode(episodeIndex,startPosition,autoplay=false)
                    "detail" -> if(detail!=null) showDetail(false) else pendingDetail?.let { openDetail(it,directPlayback,autoplay=false) } ?: showCatalog()
                    else -> showCatalog(load=!localCatalog() && catalog.isEmpty() && (tab==0 || tab==2 || (tab==1 && query.isNotBlank())))
                }
            } else {
                val waiting=deferredWork; deferredWork=null; waiting?.apply?.invoke()
            }
            if(screen=="catalog") favoriteMonitor.check()
            if(screen=="player") syncMediaSession()
        } else libraryLoadError?.let(::showLibraryError)
    }
    override fun onPause() {
        updater.pause()
        foreground=false; main.removeCallbacks(tick); cancelRecovery(); cancelPrefetch(); mediaSession.deactivate()
        sleepTimer.cancel(); favoriteMonitor.stop(); detailAutoplay=false; requestedAutoplay=false; pausedForLifecycle=true
        player?.pause(); saveProgress(); library.flush(); super.onPause()
    }
    override fun onStop() {
        restoreStoppedPage=true; generation++; cancelWork(); tvTools.close()
        if(screen=="player") { startPosition=currentPosition(); saveProgress(); releasePlayer() }
        artwork.cancelPage(clearMemory=true); library.flush(); super.onStop()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if(::artwork.isInitialized) artwork.trimMemory(level)
        if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cancelPrefetch()
    }
    override fun onDestroy() {
        generation++; cancelWork()
        if(networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        seasonsJob?.cancel(true); seasonsJob=null; ++seasonsRequestId
        favoriteMonitor.destroy(); tvTools.destroy(); updater.destroy(); saveProgress(); releasePlayer(); library.close()
        artwork.close(); releaseCatalogViews(); mediaSession.release(); main.removeCallbacksAndMessages(null)
        io.shutdownNow(); prefetchWorker.shutdownNow(); danmakuWorker.shutdownNow(); seasonsWorker.shutdownNow(); networkCleanup.shutdown()
        Thread({ repository.http.dispatcher.cancelAll(); repository.http.connectionPool.evictAll(); repository.http.dispatcher.executorService.shutdown() },"hongguotv-network-cleanup").start()
        super.onDestroy()
    }
}
