package com.wildstring.app.data

import okhttp3.ResponseBody
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import retrofit2.http.*

interface Api {
    @POST("api/v1/manage/tracks/{track}/split/analyze")
    suspend fun analyzeSplit(
        @Path("track") track: String, @Header("X-Wildstring-Library") library: String,
        @Tag owner: RequestOwner, @Body body: JsonObject,
    ): SplitAnalysis

    @POST("api/v1/manage/tracks/{track}/split")
    suspend fun splitTrack(
        @Path("track") track: String, @Header("X-Wildstring-Library") library: String,
        @Tag owner: RequestOwner, @Body body: JsonObject,
    ): SplitResult

    @POST("api/v1/manage/tracks/{track}/unsplit")
    suspend fun unsplitTrack(
        @Path("track") track: String, @Header("X-Wildstring-Library") library: String,
        @Tag owner: RequestOwner, @Body body: JsonObject = JsonObject(),
    ): UnsplitResult

    @GET("api/v1/sharing") suspend fun sharing(@Tag owner: RequestOwner): Sharing
    @GET("api/v1/sharing/submissions/{id}") suspend fun submission(
        @Path("id") id: String, @Tag owner: RequestOwner,
    ): Submission
    @Streaming @GET suspend fun submissionPreview(@Url url: String, @Tag owner: RequestOwner): ResponseBody
    @POST("api/v1/sharing/submissions/{id}/{action}") suspend fun decideSubmission(
        @Path("id") id: String, @Path("action") action: String, @Body decision: JsonObject, @Tag owner: RequestOwner,
    )
    @POST("api/v1/books/{id}/withdraw") suspend fun withdrawBook(@Path("id") id: String, @Tag owner: RequestOwner, @Body body: JsonObject = JsonObject())
    @POST("api/v1/books/{id}/trash") suspend fun trashBook(@Path("id") id: String, @Tag owner: RequestOwner, @Body body: JsonObject = JsonObject())
    @GET("api/v1/books/trash") suspend fun bookTrash(@Tag owner: RequestOwner): BookItems<TrashedBook>
    @POST("api/v1/books/{id}/restore") suspend fun restoreBook(@Path("id") id: String, @Tag owner: RequestOwner, @Body body: JsonObject = JsonObject())

    @PUT("api/v1/sharing/{kind}/{id}/display") suspend fun setDisplay(
        @Path("kind") kind: String, @Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner,
    )
    @GET("api/v1/sharing/{kind}/{id}/members") suspend fun libraryMembers(
        @Path("kind") kind: String, @Path("id") id: String, @Tag owner: RequestOwner,
    ): LibraryMembers
    @PUT("api/v1/sharing/{kind}/{id}/members/{user}") suspend fun changeMember(
        @Path("kind") kind: String, @Path("id") id: String, @Path("user") user: String,
        @Body body: JsonObject, @Tag owner: RequestOwner,
    )
    @Multipart @POST("api/v1/manage/library/upload") suspend fun uploadMusic(
        @Query("library_id") libraryId: String, @Part file: okhttp3.MultipartBody.Part, @Tag owner: RequestOwner,
    ): JsonObject
    @POST("api/v1/manage/library/scan") suspend fun scanMusicLibrary(
        @Header("X-Wildstring-Library") id: String, @Tag owner: RequestOwner,
    ): retrofit2.Response<JsonObject>
    @GET("api/v1/missing-tracks") suspend fun missingTracks(
        @Query("playlist_id") playlistId: String?, @Query("offset") offset: Int, @Tag owner: RequestOwner,
    ): Page<MissingTrack>
    @PUT("api/v1/missing-tracks/{id}") suspend fun replaceMissingTrack(
        @Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner,
    ): retrofit2.Response<Unit>
    @DELETE("api/v1/missing-tracks/{id}") suspend fun removeMissingTrack(
        @Path("id") id: String, @Query("playlist_id") playlistId: String?, @Tag owner: RequestOwner,
    ): retrofit2.Response<Unit>

    @GET("api/v1/libraries") suspend fun libraries(@Query("include_disabled") includeDisabled: Boolean = false): List<MusicLibrary>
    @GET("api/v1/manage/users") suspend fun users(): AccountList
    @PUT("api/v1/podcasts/{id}/follow") suspend fun followPodcast(@Path("id") id: String, @Body body: PodcastFollow, @Tag owner: RequestOwner): PodcastFollow
    @POST suspend fun uploadAvatar(@Url url: String, @Body body: okhttp3.RequestBody, @Tag owner: RequestOwner): retrofit2.Response<JsonObject>
    @GET suspend fun agentGet(@Url url: String, @Tag owner: RequestOwner? = null): retrofit2.Response<JsonObject>
    @POST suspend fun agentPost(@Url url: String, @Body body: JsonObject, @Tag policy: AgentRequestPolicy? = null, @Tag owner: RequestOwner? = null): retrofit2.Response<JsonObject>
    @PATCH suspend fun agentPatch(@Url url: String, @Body body: JsonObject): retrofit2.Response<JsonObject>
    @PUT suspend fun agentPut(@Url url: String, @Body body: JsonObject, @Tag owner: RequestOwner? = null): retrofit2.Response<JsonObject>
    @DELETE suspend fun agentDelete(@Url url: String, @Tag owner: RequestOwner? = null): retrofit2.Response<JsonObject>
    @GET suspend fun objectGet(@Url url: String): JsonObject
    @POST suspend fun objectPost(@Url url: String, @Body body: JsonObject): JsonObject
    @PUT suspend fun objectPut(@Url url: String, @Body body: JsonObject): JsonObject
    @Streaming @GET suspend fun coverImage(@Url url: String, @Tag owner: RequestOwner): ResponseBody
    @GET suspend fun playlist(@Url url: String, @Query("include_unavailable") includeUnavailable: Boolean = true): Playlist
    @PUT suspend fun updatePlaylist(@Url url: String, @Body body: PlaylistUpdate): Playlist
    @DELETE suspend fun deletePlaylist(@Url url: String, @Query("version") version: Int): retrofit2.Response<Unit>
    @PUT suspend fun reorderPlaylist(@Url url: String, @Body body: AddTracks): Playlist
    @GET("api/v1/listening/summary") suspend fun listeningSummary(): ListeningSummary
    @GET("api/v1/playback/state") suspend fun sharedPlayback(@Tag owner: RequestOwner? = null): SharedPlayback
    @HEAD suspend fun checkStream(@Url url: String, @Tag owner: RequestOwner)
    @PUT("api/v1/playback/state") suspend fun saveSharedPlayback(@Body body: JsonObject, @Tag owner: RequestOwner? = null): SharedPlayback
    @GET("api/v1/recommendations/home") suspend fun homeRecommendations(): HomeRecommendations
    @GET("api/v1/recommendations/daily/cached") suspend fun existingDaily(@Tag owner: RequestOwner, @Header("X-Wildstring-Library") libraryId: String? = null): retrofit2.Response<DailyRecommendations>
    @GET("api/v1/recommendations/daily") suspend fun daily(@Tag policy: AgentRequestPolicy? = AgentRequestPolicy()): DailyRecommendations
    @POST("api/v1/recommendations/daily/refresh") suspend fun refreshDaily(@Body body: JsonObject = JsonObject(), @Tag policy: AgentRequestPolicy? = AgentRequestPolicy()): DailyRecommendations
    @GET("api/v1/recommendations/preferences") suspend fun recommendationPreferences(): RecommendationPreferences
    @PUT("api/v1/recommendations/preferences") suspend fun saveRecommendationPreferences(@Body body: JsonObject): RecommendationPreferences
    @POST("api/v1/recommendations/feedback") suspend fun recommendationFeedback(@Body body: RecommendationFeedback, @Tag owner: RequestOwner? = null): ResponseBody
    @GET("api/v1/recommendations/external") suspend fun externalMusic(@Tag policy: AgentRequestPolicy? = AgentRequestPolicy()): ExternalMusicResult
    @POST("api/v1/recommendations/external/refresh") suspend fun refreshExternalMusic(@Body body: JsonObject = JsonObject(), @Tag policy: AgentRequestPolicy? = AgentRequestPolicy()): ExternalMusicResult
    @POST("api/v1/recommendations/external/feedback") suspend fun externalMusicFeedback(@Body body: ExternalMusicFeedback): JsonObject
    @GET("api/v1/recommendations/rankings") suspend fun listeningRankings(@Query("scope") scope: String = "personal",
        @Query("period") period: String = "30d", @Query("metric") metric: String = "plays", @Query("limit") limit: Int = 20,
        @Query("offset") offset: Int = 0): ListeningRankings
    @POST("api/v1/ai/discover") suspend fun discover(@Body body: DiscoveryRequest, @Tag policy: AgentRequestPolicy? = AgentRequestPolicy()): DiscoveryResult
    @GET("api/v1/lastfm") suspend fun lastfm(): LastfmStatus
    @POST("api/v1/lastfm/authorize") suspend fun authorizeLastfm(): AuthorizationUrl
    @PUT("api/v1/lastfm") suspend fun updateLastfm(@Body body: LastfmPreferences): LastfmStatus
    @DELETE("api/v1/lastfm") suspend fun disconnectLastfm(): retrofit2.Response<Unit>
    @GET("api/v1/auth/status") suspend fun status(): AuthStatus
    @POST("api/v1/auth/login") suspend fun login(@Body body: LoginRequest): ResponseBody
    @POST("api/v1/auth/qr/start") suspend fun startQrLogin(@Body body: JsonObject = JsonObject()): QrLoginRequest
    @POST("api/v1/auth/qr/poll") suspend fun pollQrLogin(@Body body: QrPoll): QrLoginStatus
    @POST("api/v1/auth/qr/cancel") suspend fun cancelQrLogin(@Body body: QrPoll)
    @POST("api/v1/auth/qr/inspect") suspend fun inspectQrLogin(@Body body: QrInspection): QrTarget
    @POST("api/v1/auth/qr/confirm") suspend fun confirmQrLogin(@Body body: QrDecision)
    @GET("api/v1/auth/devices") suspend fun loginDevices(): LoginDevices
    @DELETE("api/v1/auth/devices/{id}") suspend fun revokeLogin(@Path("id") id: String)
    @DELETE("api/v1/auth/devices") suspend fun revokeOtherLogins()
    @POST("api/v1/auth/logout") suspend fun logout(): retrofit2.Response<Unit>
    @POST("api/v1/auth/password") suspend fun changePassword(@Header("Cookie") cookie: String, @Body body: PasswordChange): retrofit2.Response<Unit>
    @PUT("api/v1/auth/profile") suspend fun updateProfile(@Body body: ProfileUpdate): Account
    @PUT("api/v1/auth/preferences") suspend fun updatePreferences(@Body body: PreferencesUpdate): Account
    @GET suspend fun tracks(@Url url: String, @Query("q") query: String, @Query("limit") limit: Int = 50, @Query("offset") offset: Int = 0, @Query("include_unavailable") includeUnavailable: Boolean = true,
        @Query("tag") tag: String? = null, @Query("genre") genre: String? = null, @Query("label") label: String? = null, @Header("X-Wildstring-Library") libraryId: String? = null): Page<Track>
    @GET suspend fun track(@Url url: String): Track
    @GET suspend fun albumDetail(@Url url: String, @Query("include_unavailable") includeUnavailable: Boolean = true): Album
    @GET("api/v1/albums") suspend fun albums(@Query("q") query: String, @Query("limit") limit: Int = 50, @Query("offset") offset: Int = 0, @Query("sort") sort: String = "title", @Query("order") order: String = "asc", @Query("include_unavailable") includeUnavailable: Boolean = true): Page<Album>
    @GET suspend fun artistAlbums(@Url url: String, @Query("q") query: String, @Query("limit") limit: Int = 50, @Query("offset") offset: Int = 0, @Query("role") role: String = "artist", @Query("sort") sort: String = "title", @Query("order") order: String = "asc", @Query("include_unavailable") includeUnavailable: Boolean = true, @Header("X-Wildstring-Library") libraryId: String? = null): Page<Album>
    @GET("api/v1/artists") suspend fun artists(@Query("q") query: String, @Query("limit") limit: Int = 50, @Query("offset") offset: Int = 0, @Query("role") role: String = "artist", @Query("include_unavailable") includeUnavailable: Boolean = true, @Header("X-Wildstring-Library") libraryId: String? = null, @Query("exact") exact: Boolean? = null): Page<Artist>
    @GET("api/v1/browse-index") suspend fun browseIndex(@Query("kind") kind: String, @Query("q") query: String,
        @Query("artist_id") artistId: String? = null, @Query("role") role: String? = null,
        @Query("album_id") albumId: String? = null, @Query("include_unavailable") includeUnavailable: Boolean = true,
        @Query("tag") tag: String? = null, @Query("genre") genre: String? = null, @Query("label") label: String? = null, @Header("X-Wildstring-Library") libraryId: String? = null): BrowseIndex
    @GET("api/v1/playlists") suspend fun playlists(@Query("limit") limit: Int = 100, @Query("offset") offset: Int = 0, @Query("include_unavailable") includeUnavailable: Boolean = true): Page<Playlist>
    @GET suspend fun lyrics(@Url url: String): Lyrics
    @PUT suspend fun favorite(@Url url: String, @Body body: FavoriteRequest): ResponseBody
    @POST("api/v1/playlists") suspend fun createPlaylist(@Body body: PlaylistRequest): Playlist
    @PUT suspend fun renamePlaylist(@Url url: String, @Body body: RenamePlaylist): Playlist
    @POST suspend fun addTracks(@Url url: String, @Body body: AddTracks): Playlist
    @DELETE suspend fun removeTrack(@Url url: String, @Query("version") version: Int): ResponseBody
    @POST("api/v1/listening") suspend fun listening(@Body body: ListeningRequest, @Tag owner: RequestOwner? = null): ResponseBody
    @GET("api/v1/books") suspend fun books(@Query("library_id") libraryId: String? = null, @Query("limit") limit: Int = 100, @Query("offset") offset: Int = 0, @Query("series_name") seriesName: String? = null, @Query("q") query: String? = null): BookItems<BookSummary>
    @GET("api/v1/books/index") suspend fun booksIndex(@QueryMap filters: Map<String, String>, @Tag owner: RequestOwner): BrowseIndex
    @GET("api/v1/books?sort=title") suspend fun booksByTitle(
        @QueryMap filters: Map<String, String>, @Query("offset") offset: Int, @Tag owner: RequestOwner,
        @Query("limit") limit: Int = 100,
    ): Page<BookTitleEntry>
    @GET("api/v1/book-libraries") suspend fun bookLibraries(): BookItems<BookLibrary>
    @POST("api/v1/book-libraries/{id}/scan") suspend fun scanBookLibrary(
        @Path("id") id: String, @Tag owner: RequestOwner,
    ): retrofit2.Response<JsonObject>
    @GET("api/v1/books/{id}") suspend fun book(@Path("id") id: String): BookSummary
    @GET("api/v1/books/metadata/sources") suspend fun bookMetadataSources(): BookItems<BookMetadataSource>
    @GET("api/v1/books/{id}/metadata/search") suspend fun searchBookMetadata(
        @Path("id") id: String,
        @Query("provider") provider: String? = null,
        @Query("sources") sources: String? = null,
        @Query("q") q: String? = null,
    ): BookItems<BookMetadataCandidate>
    @POST("api/v1/books/{id}/rescan") suspend fun rescanBook(@Path("id") id: String, @Tag owner: RequestOwner): JsonObject
    @DELETE("api/v1/books/{id}/progress") suspend fun clearBookProgress(@Path("id") id: String, @Tag owner: RequestOwner)
    @POST("api/v1/books/{id}/progress/complete") suspend fun completeBook(@Path("id") id: String, @Tag owner: RequestOwner)
    @GET("api/v1/books/{id}/metadata") suspend fun bookMetadata(@Path("id") id: String): JsonObject
    @PATCH("api/v1/books/{id}/metadata") suspend fun updateBookMetadata(
        @Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner,
    ): JsonObject
    @PATCH("api/v1/books/{id}/audiobook/chapters/{index}") suspend fun updateBookAudioChapter(
        @Path("id") id: String, @Path("index") index: Int, @Body body: JsonObject, @Tag owner: RequestOwner,
    ): JsonObject
    @Multipart
    @POST("api/v1/books/{id}/cover") suspend fun uploadBookCover(
        @Path("id") id: String, @Part file: okhttp3.MultipartBody.Part, @Tag owner: RequestOwner,
    ): JsonObject
    @Multipart
    @POST("api/v1/books/{id}/ebook") suspend fun attachBookEbook(
        @Path("id") id: String, @Part file: okhttp3.MultipartBody.Part, @Tag owner: RequestOwner,
    ): JsonObject
    @POST("api/v1/books/{id}/pair") suspend fun pairBook(
        @Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner,
    ): JsonObject
    @POST("api/v1/books/{id}/split") suspend fun splitBook(
        @Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner,
    ): JsonObject
    @Streaming @GET("api/v1/books/{id}/ebook/download")
    suspend fun pdfOriginal(@Path("id") id: String, @Tag owner: RequestOwner): ResponseBody
    @GET suspend fun pdfPage(@Url url: String, @Tag owner: RequestOwner): ResponseBody
    @GET("api/v1/books/{id}/ebook/pdf/{sha}/outline")
    suspend fun pdfOutline(@Path("id") id: String, @Path("sha") sha: String, @Tag owner: RequestOwner): List<BookChapter>
    @GET("api/v1/books/{id}/ebook/pdf/{sha}/search")
    suspend fun pdfSearch(@Path("id") id: String, @Path("sha") sha: String, @Query("q") query: String, @Tag owner: RequestOwner): BookSearchResult<PdfSearchHit>
    @GET suspend fun pdfPins(@Url url: String, @Tag owner: RequestOwner): List<PdfPin>
    @GET suspend fun pdfSticky(@Url url: String, @Tag owner: RequestOwner): PdfSticky
    @PUT suspend fun savePdfSticky(@Url url: String, @Body sticky: PdfSticky, @Tag owner: RequestOwner): JsonObject
    @DELETE suspend fun deletePdfSticky(@Url url: String, @Query("version") version: Int, @Tag owner: RequestOwner)
    @POST suspend fun pdfExcerpt(@Url url: String, @Body area: JsonObject, @Tag owner: RequestOwner): ResponseBody
    @GET suspend fun pdfLines(@Url url: String, @Tag owner: RequestOwner): List<List<Float>>
    @GET("api/v1/books/{id}/ebook/pdf/{sha}/ink-pages")
    suspend fun inkPages(@Path("id") id: String, @Path("sha") sha: String, @Tag owner: RequestOwner): List<InkPageSummary>
    @GET("api/v1/books/{id}/ebook/pdf/{sha}/ink-notes")
    suspend fun pdfInkNotes(@Path("id") id: String, @Path("sha") sha: String, @Tag owner: RequestOwner): BookItems<PdfInkNote>
    @PUT("api/v1/books/{id}/ebook/pdf/{sha}/{page}/ink-note")
    suspend fun savePdfInkNote(@Path("id") id: String, @Path("sha") sha: String, @Path("page") page: Int, @Body body: JsonObject, @Tag owner: RequestOwner): PdfInkNote

    @GET("api/v1/reader-fonts")
    suspend fun readerFonts(@Tag owner: RequestOwner): ReaderFontsResponse
    @Multipart
    @POST("api/v1/reader-fonts")
    suspend fun uploadReaderFont(
        @Part file: okhttp3.MultipartBody.Part,
        @Part("name") name: okhttp3.RequestBody?,
        @Tag owner: RequestOwner,
    ): ReaderFont
    @DELETE("api/v1/reader-fonts/{id}")
    suspend fun deleteReaderFont(@Path("id") id: String, @Tag owner: RequestOwner): retrofit2.Response<Unit>
    @Streaming @GET
    suspend fun downloadReaderFont(@Url url: String, @Tag owner: RequestOwner): ResponseBody
    @GET("api/v1/books/note-settings")
    suspend fun bookNoteSettings(@Tag owner: RequestOwner): BookNoteSettings
    @PUT("api/v1/books/note-settings")
    suspend fun updateBookNoteSettings(@Body body: BookNoteSettings, @Tag owner: RequestOwner): BookNoteSettings
    @GET("api/v1/books/notes/search")
    suspend fun searchBookNotes(
        @Query("q") query: String,
        @Query("library_id") libraryId: String? = null,
        @Query("limit") limit: Int = 50,
        @Query("offset") offset: Int = 0,
        @Tag owner: RequestOwner,
    ): BookNoteSearchResponse
    @GET suspend fun pdfInk(@Url url: String, @Tag owner: RequestOwner): PdfInk
    @PUT suspend fun savePdfInk(@Url url: String, @Body ink: PdfInk, @Tag owner: RequestOwner): JsonObject
    @GET("api/v1/books/{id}/tts-preferences")
    suspend fun readingPreferences(@Path("id") id: String, @Tag owner: RequestOwner): JsonObject
    @PUT("api/v1/books/{id}/tts-preferences")
    suspend fun saveReadingPreferences(@Path("id") id: String, @Tag owner: RequestOwner, @Body body: JsonObject): JsonObject
    @POST("api/v1/books/{id}/ebook/tts")
    suspend fun paragraphSpeech(@Path("id") id: String, @Tag owner: RequestOwner, @Body body: SpeechRequest): JsonObject
    @GET("api/v1/books/{id}/ebook/tts/audio/{key}")
    suspend fun paragraphAudio(@Path("id") id: String, @Path("key") key: String, @Tag owner: RequestOwner): ResponseBody
    @POST("api/v1/books/{id}/ebook/translate")
    suspend fun paragraphTranslation(@Path("id") id: String, @Tag owner: RequestOwner, @Body body: TranslationRequest): JsonObject
    @GET("api/v1/books/{id}/ebook/manifest") suspend fun bookManifest(@Path("id") id: String): BookManifest
    @GET("api/v1/books/{id}/ebook/chapters/{index}") suspend fun bookChapter(
        @Path("id") id: String, @Path("index") index: Int,
    ): BookChapterContent
    @GET("api/v1/books/{id}/ebook/search") suspend fun searchBookEbook(
        @Path("id") id: String, @Query("q") query: String, @Tag owner: RequestOwner,
    ): BookSearchResult<EbookSearchHit>
    @GET("api/v1/books/{id}/ebook/recall") suspend fun recallBookEbook(
        @Path("id") id: String,
        @Query("q") query: String,
        @Query("spine_index") spine: Int,
        @Query("block_index") block: Int,
        @Query("char_offset") offset: Int,
        @Tag owner: RequestOwner,
    ): EbookRecall
    @GET("api/v1/books/{id}/audiobook/transcripts/search") suspend fun searchBookTranscripts(
        @Path("id") id: String, @Query("q") query: String, @Tag owner: RequestOwner,
    ): BookSearchResult<BookTranscriptHit>
    @GET("api/v1/books/{id}/audiobook/transcripts/{chapter}")
    suspend fun audioTranscript(@Path("id") id: String, @Path("chapter") chapter: Int, @Tag owner: RequestOwner): BookTranscript
    @GET("api/v1/books/{id}/audiobook/transcripts/{chapter}/reference")
    suspend fun audioTranscriptReference(
        @Path("id") id: String,
        @Path("chapter") chapter: Int,
        @Query("reference_book_id") referenceBookId: String? = null,
        @Query("reference_spine") referenceSpine: Int? = null,
        @Tag owner: RequestOwner,
    ): TranscriptReferenceMatch
    @POST("api/v1/books/{id}/audiobook/transcribe")
    suspend fun transcribeChapter(@Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner): JsonObject
    @POST("api/v1/books/{id}/audiobook/recap")
    suspend fun audioRecap(@Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner,
                           @Tag policy: AgentRequestPolicy = AgentRequestPolicy()): JsonObject
    @GET("api/v1/books/{id}/audiobook") suspend fun bookAudio(@Path("id") id: String): BookAudioManifest
    @GET("api/v1/books/{id}/chapter-progress")
    suspend fun bookChapterProgress(@Path("id") id: String, @Tag owner: RequestOwner): BookChapterHistory
    @GET("api/v1/books/{id}/{kind}-progress") suspend fun bookProgress(
        @Path("id") id: String, @Path("kind") kind: String, @Tag owner: RequestOwner,
    ): BookCheckpoint
    @PUT("api/v1/books/{id}/{kind}-progress") suspend fun saveBookProgress(
        @Path("id") id: String, @Path("kind") kind: String, @Body body: JsonObject, @Tag owner: RequestOwner,
        @Header("X-Wildstring-Handoff") handoff: String? = null,
    ): BookCheckpoint
    @GET("api/v1/books/{id}/bookmarks") suspend fun bookBookmarks(@Path("id") id: String): BookItems<JsonObject>
    @POST("api/v1/books/{id}/bookmarks") suspend fun addBookBookmark(
        @Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner,
    ): JsonObject
    @DELETE("api/v1/books/{id}/bookmarks/{markId}") suspend fun deleteBookBookmark(
        @Path("id") id: String, @Path("markId") markId: String, @Tag owner: RequestOwner,
    ): retrofit2.Response<Unit>
    @GET("api/v1/books/{id}/annotations") suspend fun bookAnnotations(@Path("id") id: String): BookItems<BookAnnotation>
    @POST("api/v1/books/{id}/annotations") suspend fun addBookAnnotation(
        @Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner,
    ): JsonObject
    @PUT("api/v1/books/{id}/annotations/{annId}") suspend fun updateBookAnnotation(
        @Path("id") id: String, @Path("annId") annId: String, @Body body: JsonObject, @Tag owner: RequestOwner,
    ): JsonObject
    @DELETE("api/v1/books/{id}/annotations/{annId}") suspend fun deleteBookAnnotation(
        @Path("id") id: String, @Path("annId") annId: String, @Tag owner: RequestOwner,
    ): retrofit2.Response<Unit>
    @Multipart
    @POST("api/v1/books") suspend fun uploadEbook(
        @Part("library_id") library: okhttp3.RequestBody,
        @Part file: okhttp3.MultipartBody.Part,
        @Tag owner: RequestOwner,
    ): JsonObject
    @GET("api/v1/podcasts") suspend fun podcasts(): List<PodcastSummary>
    @GET("api/v1/podcasts/publishers") suspend fun podcastPublishers(@Tag owner: RequestOwner): List<PodcastPublisher>
    @GET("api/v1/podcasts/publishers/{id}") suspend fun podcastPublisher(@Path("id") id: String, @Tag owner: RequestOwner): PodcastPublisherDetail
    @PUT("api/v1/podcasts/{id}/publisher") suspend fun assignPodcastPublisher(@Path("id") id: String,
        @Body body: PodcastPublisherAssignment, @Tag owner: RequestOwner): PodcastDetail
    @POST("api/v1/podcasts/episodes/{id}/download") suspend fun savePodcastEpisode(@Path("id") id: String, @Tag owner: RequestOwner): PodcastSaveResult
    @DELETE("api/v1/podcasts/episodes/{id}/download") suspend fun releasePodcastEpisode(@Path("id") id: String, @Tag owner: RequestOwner): PodcastSaveResult
    @POST("api/v1/podcasts") suspend fun addPodcast(@Query("library_id") libraryId: String, @Body body: PodcastSubscribeRequest, @Tag owner: RequestOwner): PodcastAddResult
    @GET("api/v1/podcasts/{id}") suspend fun podcastDetail(@Path("id") id: String): PodcastDetail
    @GET("api/v1/podcasts/episodes/{id}") suspend fun podcastEpisode(@Path("id") id: String): PodcastEpisode
    @POST("api/v1/podcasts/{id}/refresh") suspend fun refreshPodcast(@Path("id") id: String, @Query("library_id") libraryId: String, @Tag owner: RequestOwner): PodcastDetail
    @GET("api/v1/podcasts/resume-mode") suspend fun podcastResumeMode(@Tag owner: RequestOwner): PodcastResumeMode
    @PUT("api/v1/podcasts/resume-mode") suspend fun updatePodcastResumeMode(@Body body: PodcastResumeMode, @Tag owner: RequestOwner): PodcastResumeMode
    @GET("api/v1/podcasts/episodes/{id}/progress") suspend fun podcastProgress(@Path("id") id: String, @Tag owner: RequestOwner): EpisodeProgress
    @PUT("api/v1/podcasts/episodes/{id}/progress") suspend fun updatePodcastProgress(
        @Path("id") id: String, @Body body: PodcastProgressUpdate, @Tag owner: RequestOwner,
        @Header("X-Wildstring-Handoff") handoff: String? = null,
    ): EpisodeProgress
    @GET("api/v1/podcasts/{id}/download-settings") suspend fun podcastDownloadSettings(@Path("id") id: String, @Tag owner: RequestOwner): PodcastDownloadSettings
    @PUT("api/v1/podcasts/{id}/download-settings") suspend fun updatePodcastDownloadSettings(@Path("id") id: String, @Body body: PodcastDownloadSettingsUpdate, @Tag owner: RequestOwner): PodcastDownloadSettings
    @PUT("api/v1/podcasts/{id}/settings") suspend fun updatePodcastServerSettings(@Path("id") id: String, @Query("library_id") libraryId: String, @Body body: JsonObject, @Tag owner: RequestOwner): PodcastDetail
    @GET("api/v1/podcasts/downloads/queue") suspend fun podcastDownloadQueue(@Query("library_id") libraryId: String, @Tag owner: RequestOwner): PodcastDownloadQueueInfo
    @GET("api/v1/podcasts/downloads/mine") suspend fun myPodcastDownloadQueue(@Tag owner: RequestOwner): PodcastDownloadQueueInfo
    @POST("api/v1/podcasts/downloads/retry-failed") suspend fun retryFailedPodcastDownloads(@Query("library_id") libraryId: String, @Tag owner: RequestOwner): PodcastRetryFailedResult
    @POST("api/v1/podcasts/downloads/clear-completed") suspend fun clearCompletedPodcastDownloads(@Query("library_id") libraryId: String, @Tag owner: RequestOwner): JsonObject
    @GET("api/v1/podcasts/playback-settings") suspend fun podcastPlaybackSettings(@Tag owner: RequestOwner): PodcastPlaybackSettings
    @PUT("api/v1/podcasts/playback-settings") suspend fun updatePodcastPlaybackSettings(@Body body: PodcastPlaybackSettingsUpdate, @Tag owner: RequestOwner): PodcastPlaybackSettings
    @GET("api/v1/podcasts/queue") suspend fun podcastQueue(@Tag owner: RequestOwner): PodcastQueueSnapshot
    @PUT("api/v1/podcasts/queue") suspend fun replacePodcastQueue(@Body body: JsonObject, @Tag owner: RequestOwner): PodcastQueueSnapshot
    @GET("api/v1/podcasts/queue/preferences") suspend fun podcastQueuePreferences(@Tag owner: RequestOwner): PodcastQueuePreferences
    @PUT("api/v1/podcasts/queue/preferences") suspend fun savePodcastQueuePreferences(@Body body: PodcastQueuePreferences, @Tag owner: RequestOwner): PodcastQueuePreferences
    @PUT("api/v1/podcasts/episodes/{episode_id}/favorite") suspend fun favoritePodcastEpisode(@Path("episode_id") episodeId: String, @Body body: PodcastFavoriteRequest, @Tag owner: RequestOwner): PodcastFavoriteResponse
    @GET("api/v1/podcasts/favorites/ids") suspend fun podcastFavoriteIds(@Tag owner: RequestOwner): PodcastFavoriteIdsResponse
    @GET("api/v1/podcasts/people/search") suspend fun podcastSpeech(
        @Query("person_id") personId: String?, @Query("name") name: String?, @Query("q") keyword: String?,
        @Query("limit") limit: Int, @Query("offset") offset: Int, @Tag owner: RequestOwner,
    ): PodcastSpeechPage
    @GET("api/v1/podcasts/episodes/{id}/speakers")
    suspend fun episodeSpeakers(@Path("id") id: String, @Tag owner: RequestOwner): EpisodeSpeakers
    @PATCH("api/v1/podcasts/episodes/{id}/speakers")
    suspend fun updateEpisodeSpeakers(@Path("id") id: String, @Body body: JsonObject, @Tag owner: RequestOwner): EpisodeSpeakers
    @GET("api/v1/podcasts/episodes/{id}/transcript") suspend fun podcastTranscript(@Path("id") id: String, @Tag owner: RequestOwner): EpisodeTranscriptResponse
    @POST("api/v1/podcasts/episodes/{id}/transcribe") suspend fun startPodcastTranscription(@Path("id") id: String, @Body body: StartTranscriptionRequest, @Tag owner: RequestOwner): EpisodeTranscriptResponse
    @DELETE("api/v1/podcasts/episodes/{id}/transcribe") suspend fun cancelPodcastTranscription(@Path("id") id: String, @Tag owner: RequestOwner): EpisodeTranscriptResponse
    @POST("api/v1/ai/catalog-gaps") suspend fun catalogGaps(@Body body: JsonObject): JsonObject
    @GET("api/v1/cast/nodes") suspend fun castNodes(@Tag owner: RequestOwner): CastNodesResponse
    @POST("api/v1/cast/nodes") suspend fun createCastNode(@Body body: CreateCastNodeRequest, @Tag owner: RequestOwner): CreateCastNodeResponse
    @DELETE("api/v1/cast/nodes/{id}") suspend fun revokeCastNode(@Path("id") id: String, @Tag owner: RequestOwner): retrofit2.Response<Unit>
    @GET("api/v1/cast/devices") suspend fun castSnapshot(@Tag owner: RequestOwner): CastSnapshot
    @POST("api/v1/cast/commands") suspend fun sendCastCommand(@Body body: CastCommandRequest, @Tag owner: RequestOwner): CastCommandResponse
}

data class EpisodeSpeakers(
    @SerializedName("transcript_version") val version: Long,
    val speakers: List<EpisodeSpeaker>,
    val people: List<SpeakerPerson>,
)

data class SpeakerPerson(val id: String, val name: String)
data class SpeakerClip(val start: Double)

data class EpisodeSpeaker(
    @SerializedName("speaker_id") val id: String,
    val name: String,
    @SerializedName("person_id") val personId: String?,
    val remembered: Boolean,
    val clip: SpeakerClip?,
    val segments: List<ServerTranscriptSegment>,
) {
    val excerpt get() = segments.firstOrNull { it.start == clip?.start } ?: segments.firstOrNull()
}
