package com.wildstring.app

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.room.Room
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.SuccessResult
import com.wildstring.app.data.*
import com.wildstring.app.playback.*
import com.wildstring.app.ui.MusicViewModel
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow

/** All requests terminate in memory, including optional account features and cover art. */
internal class ScreenLibrary(private val beforeRequest: (String) -> Unit = {}) {
    val account = Account("listener", "林间来信")
    private val albums = listOf(
        "岸边来信", "白露", "晨间渡口", "冬日慢车", "风从山南来", "旷野回声", "蓝调时分",
        "那年夏天，在很远的海岸线", "晴窗", "日落之前", "山谷回音", "晚风", "小城手记", "远帆",
    ).mapIndexed { index, title ->
        val artist = listOf("鹿川", "白榆乐队", "林屿", "晚潮双人组", "北岸", "许舟", "陈安")[index % 7]
        Album("album-$index", title, listOf(artist), 8 + index, "track-$index", libraryId = "music")
    }
    val tracks = listOf("海边的灯塔", "山间小路", "向北而行", "第一次下雪", "无名花园", "蓝色公路")
        .mapIndexed { index, title ->
            val album = albums[index]
            Track("track-$index", title, album.artists, album.title, 236_000L + index * 7_000L,
                hasCover = true, loved = index == 0, format = "flac", albumId = album.id, libraryId = "music")
        }
    val playlists = listOf(Playlist("favorites-listener", "我喜欢", "favorites", 1, 1, null)) +
        listOf("周末骑行", "夜间阅读", "在海边散步", "山间信号", "窗边听雨", "远行前的清晨")
            .mapIndexed { i, name -> Playlist("list-$i", name, "manual", 1, 10 + i, if (i == 0) null else tracks[i].id) }
    private val chapters = listOf("渡口的石阶", "潮汐的刻度", "灯塔以北", "漂来的种子", "远处的群岛", "松林与海")
        .mapIndexed { i, name -> BookChapter(i, name) }
    @Volatile var bookLibrary = BookLibrary("book", "藏书", role = LibraryRole.Contributor, displayed = true)
    private val titles = listOf(
        "海岸地理笔记", "北方的旷野", "和树木一起过冬", "无声之城", "寻找古老的河流", "一个人的岛屿",
        "漫长的白昼", "远山来客", "城南的旧书店", "最后一班渡轮", "星图", "山顶的气象站",
    )
    val books = titles.mapIndexed { i, title ->
        val author = listOf("陆屿", "江南星", "沈林", "苏晴")[i % 4]
        BookSummary(
            "book-$i", title, null, listOf(author), bookLibrary.id, hasEbook = true, hasAudiobook = i % 3 == 1,
            hasCover = i != 1 && i != titles.lastIndex, role = bookLibrary.role,
            progressStatus = when (i) { 0 -> "in_progress"; 2 -> "finished"; else -> "unread" },
            resumeKind = if (i == 0) "reading" else null,
            readingProgress = if (i == 0) BookCarrierProgress(chapters[1].title, .28, spineIndex = 1) else null,
            ebookSummary = BookEbookSummary("epub", chapters.size, 56_000),
        )
    }
    val shows = listOf("穿行城市", "博物馆夜谈", "去海边录音", "独立书店", "早餐与科学", "留声机")
        .mapIndexed { i, title ->
            PodcastSummary("show-$i", title, "小满工作室", "从街巷、河流和建筑出发，听见城市里的人与事。",
                feedUrl = "https://screens.invalid/feed/$i", coverUrl = "https://screens.invalid/show-$i/cover",
                totalEpisodes = 5 + i, unplayedEpisodes = 3 + i, followed = true)
        }
    val episodes = listOf("街角还亮着灯的修理铺", "在城市里寻找消失的河流", "桥上的一天", "地下车站的声音", "旧城散步指南")
        .mapIndexed { i, title ->
            PodcastEpisode("episode-$i", shows.first().id, "guid-$i", title, audioUrl = "https://screens.invalid/audio/$i",
                durationSeconds = 1800 + i * 120, positionSeconds = if (i == 1) 600 else 0, completed = i == 2)
        }
    val home = HomeRecommendations(
        resumeTrack = tracks.first(), positionMs = 85_000,
        resumeEpisode = HomeEpisode(episodes[1].id, episodes[1].title, shows[0].id, shows[0].title, shows[0].coverUrl, 600),
        resumeBook = books.first(), albums = albums.take(6), books = books.take(6),
        episodes = shows.take(3).mapIndexed { i, show ->
            HomeEpisode("new-$i", episodes[i + 2].title, show.id, show.title, show.coverUrl)
        },
    )

    var response: ((String, okhttp3.Request) -> Any?)? = null
    private val gson = networkGson()
    val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath.removePrefix("/api/v1/")
        beforeRequest(path)
        val data = response?.invoke(path, request) ?: when (path) {
            "auth/status" -> AuthStatus(configured = true, authenticated = true, user = account)
            "auth/avatar/info" -> emptyMap<String, String>()
            "agent/drafts" -> mapOf("total" to 3, "items" to listOf(
                mapOf("id" to "coast", "kind" to "metadata", "status" to "pending", "version" to 2,
                    "title" to "岸边来信 · 补齐现场录音资料",
                    "before" to mapOf("title" to "岸边来信", "artists" to listOf("林屿"), "date" to "2023"),
                    "payload" to mapOf("overrides" to mapOf("title" to "岸边来信（现场）", "artists" to listOf("林屿", "陈乐"), "date" to "2023-04-12")),
                    "evidence" to listOf(mapOf("source" to "录音手册", "summary" to "演出曲目表列出了现场嘉宾与录制日期。"))),
                mapOf("id" to "morning", "kind" to "album_metadata", "status" to "pending", "version" to 1, "title" to "白露 · 核对专辑简介"),
                mapOf("id" to "forest", "kind" to "metadata", "status" to "pending", "version" to 1, "title" to "山间小路 · 确认发行日期"),
            ))
            "agent/access" -> mapOf("enabled" to false)
            "libraries" -> listOf(MusicLibrary("music", "唱片", role = LibraryRole.Viewer, displayed = true))
            "sharing" -> Sharing(listOf(
                SharingSpace("music", "music", "唱片", LibraryRole.Viewer, displayed = true, requireConfirmation = false),
                SharingSpace("book", bookLibrary.id, bookLibrary.name, LibraryRole.Contributor,
                    displayed = bookLibrary.displayed, requireConfirmation = false, storageMode = bookLibrary.storageMode),
                SharingSpace("podcast", "podcast", "播客", LibraryRole.Viewer, displayed = true, requireConfirmation = false),
            ))
            "tracks" -> Page(tracks, tracks.size, 6, 0)
            "tracks/track-0/lyrics" -> Lyrics("synced", listOf(
                "海风吹起白色的帆", "晚霞铺满了海湾", "远处的灯塔", "在波光里摇晃", "我们沿着潮水回家",
            ).mapIndexed { i, line -> LyricLine(i * 36_000L, line) })
            "recommendations/home" -> home
            "recommendations/daily" -> DailyRecommendations("daily", "2026-01-01", tracks.map { RecommendationItem(it) })
            "albums" -> Page(albums, albums.size, CATALOG_PAGE_SIZE, 0)
            "browse-index" -> BrowseIndex("albums", albums.size, (listOf("0–9") + ('A'..'Z').map { it.toString() } + "#").map {
                val offset = "ABCDFKLNQRSWXY".indexOf(it).takeIf { index -> index >= 0 }
                BrowseGroup(it, offset, if (offset == null) 0 else 1)
            })
            "playlists" -> Page(playlists, playlists.size, CATALOG_PAGE_SIZE, 0)
            "listening/summary" -> ListeningSummary(30, 9_120_000, tracks.size, 1)
            "missing-tracks" -> Page<MissingTrack>(emptyList(), 0, 50, 0)
            "book-libraries" -> BookItems(listOf(bookLibrary))
            "books" -> BookItems(if (bookLibrary.displayed) books else emptyList())
            "books/book-0" -> books.first()
            "books/book-0/ebook/manifest" -> BookManifest(chapters, "synthetic")
            "books/book-0/chapter-progress" -> BookChapterHistory(emptyMap(), emptyMap(), emptySet())
            "podcasts" -> shows
            "podcasts/people/search" -> PodcastSpeechPage(episodes.zip(listOf(
                868.0 to "每个城市都有自己的时钟，修理铺的卷帘门总是最先响起来。",
                315.0 to "沿着老河道走，听到的不只是流水，还有城市的呼吸。",
                1267.0 to "我在桥上留了整整一天，记录一座城市从早到晚的声音。",
                76.0 to "站台上有一种别处听不到的城市节奏。",
            )) { ep, (seconds, speech) -> PodcastSpeech("lin", "林川", ep.podcastId, shows.first().title,
                ep.id, ep.title, seconds, speech) }, false)
            "podcasts/show-0" -> PodcastDetail(shows.first(), episodes)
            "podcasts/resume-mode" -> PodcastResumeMode("auto")
            "podcasts/queue" -> PodcastQueueSnapshot()
            "podcasts/queue/preferences" -> PodcastQueuePreferences()
            "podcasts/favorites/ids" -> PodcastFavoriteIdsResponse()
            else -> null
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (data == null) 404 else 200)
            .message("Fixture").body(gson.toJson(data).toResponseBody("application/json".toMediaType())).build()
    }.build()

    fun createViewModel(activity: ComponentActivity, images: ImageLoader = images(activity.application)): MusicViewModel {
        val context = activity.application
        AppLanguage.install(context)
        shadowOf(context).declareComponentUnbindable(ComponentName(context, PlaybackService::class.java))
        val session = SessionStore(context).apply {
            configure("https://screens.invalid/", false)
            write("wildstring_session=synthetic; Path=/; Max-Age=3600")
            bindAccount(this@ScreenLibrary.account)
        }
        val settings = AppSettings(context)
        val cache = ClientCache(context, session, settings)
        val database = Room.inMemoryDatabaseBuilder(context, QueueDatabase::class.java).build()
        val downloads = OfflineDownloads(context, session, client)
        val repo = Repository(context, session, client, database, cache, settings, downloads)
        // A paused UI never reads audio. Avoid opening Media3's separate on-disk cache and database.
        val audioCache = Shadow.newInstanceOf(AudioCache::class.java)
        val factory = viewModelFactory {
            initializer {
                MusicViewModel(
                    repo, images, settings, CastSessionBinding(), PlaybackSharing(context, repo),
                    PodcastProgress(context, repo), SleepTimer(), audioCache,
                    PlaybackHealth(), PlaybackResolver(session, client, cache, downloads), context,
                ).apply {
                    // The Compose rule destroys the activity and clears this ViewModel after each test.
                    addCloseable {
                        images.shutdown()
                        database.close()
                    }
                }
            }
        }
        return ViewModelProvider(activity, factory)[MusicViewModel::class.java]
    }

    fun images(context: Context): ImageLoader {
        // A distinct, synchronous image for each title keeps Coil's loading frames out of the baselines.
        val covers = listOf("#275B55", "#BB6A48", "#527993", "#8E6259", "#58604B", "#976038", "#42465D")
            .mapIndexed { index, color ->
                Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).also { image ->
                    val canvas = Canvas(image)
                    canvas.drawColor(Color.parseColor(color))
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                    paint.color = Color.rgb(255, 216, 157)
                    canvas.drawCircle(60f + index * 22f, 86f, 43f, paint)
                    paint.color = Color.argb(148, 22, 45, 42)
                    canvas.drawCircle(35f + index * 30f, 384f, 244f, paint)
                    paint.color = Color.argb(150, 223, 165, 103)
                    canvas.drawCircle(246f - index * 27f, 413f, 217f, paint)
                }
            }
        return ImageLoader.Builder(context).networkObserverEnabled(false).diskCache(null).components {
            add(Interceptor { chain ->
                val id = chain.request.data.toString().substringBeforeLast("/cover").substringAfterLast('-')
                val image = covers[(id.toIntOrNull() ?: 0) % covers.size]
                SuccessResult(BitmapDrawable(context.resources, image), chain.request, DataSource.MEMORY_CACHE)
            })
        }.build()
    }
}
