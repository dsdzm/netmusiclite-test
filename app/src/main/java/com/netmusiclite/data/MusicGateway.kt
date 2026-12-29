package com.netmusiclite.data

import org.json.JSONArray
import org.json.JSONObject

@Suppress("UNUSED_PARAMETER")
object MusicGateway {
    @Volatile private var gatewayError: String? = null
    private val albumOverrides = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
    private val playlistOverrides = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()

    private fun <T> unsupported(feature: String): T? {
        gatewayError = "当前接口版本不支持$feature"
        return null
    }

    private suspend fun request(path: String, body: JSONObject = JSONObject()): JSONObject? {
        val j = NcmApi.request(path, body)
        val code = j.optJSONObject("body")?.optInt("code") ?: j.optInt("code", -1)
        gatewayError = if (code == 200) null else j.optString("msg").ifBlank { j.optString("message").ifBlank { "请求失败($code)" } }
        return j.takeIf { code == 200 }
    }

    private fun parseSongs(a: JSONArray?): List<Song> =
        (0 until (a?.length() ?: 0)).mapNotNull { i -> a?.optJSONObject(i)?.let { NcmApi.parseSong(it) } }.filter { it.id > 0 }

    private fun parsePlaylist(o: JSONObject, uid: Long): PlaylistItem = PlaylistItem(
        id = o.optLong("id"), name = o.optString("name"), coverUrl = o.optString("coverImgUrl"),
        trackCount = o.optInt("trackCount"), playCount = o.optLong("playCount"),
        isMine = o.optJSONObject("creator")?.optLong("userId")?.takeIf { it > 0 }?.let { it == uid }
            ?: !(o.optBoolean("subscribed") || o.optInt("subscribed") == 1),
        specialType = o.optInt("specialType"), subscribed = o.optBoolean("subscribed") || o.optInt("subscribed") == 1,
        creatorName = o.optJSONObject("creator")?.optString("nickname"),
    )

    private suspend fun loadUserPlaylists(uid: Long): List<PlaylistItem>? {
        val out = LinkedHashMap<Long, PlaylistItem>()
        var offset = 0
        while (offset < 1000) {
            val j = request("/user/playlist", JSONObject().put("uid", uid).put("limit", 100).put("offset", offset).put("includeVideo", true)) ?: return null
            val a = j.optJSONArray("playlist") ?: return null
            val before = out.size
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { parsePlaylist(it, uid) }?.takeIf { it.id > 0 }?.let { out[it.id] = it }
            if (!j.optBoolean("more") || a.length() == 0 || before == out.size) break
            offset += a.length().coerceAtMost(100)
        }
        return out.values.toList()
    }

    private suspend fun loadAlbums(): List<AlbumItem>? {
        val out = LinkedHashMap<Long, AlbumItem>()
        var offset = 0
        while (true) {
            val j = request("/album/sublist", JSONObject().put("limit", 100).put("offset", offset).put("total", true)) ?: return null
            val a = j.optJSONArray("albums") ?: j.optJSONArray("data") ?: return null
            val before = out.size
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                AlbumItem(o.optLong("id"), o.optString("name"), o.optString("picUrl"), o.optJSONObject("artist")?.optString("name").orEmpty(), o.optLong("publishTime"), o.optInt("size"))
            }?.let { out[it.id] = it }
            if (!j.optBoolean("hasMore") || out.size == before) break
            offset += a.length()
        }
        return out.values.toList()
    }

    private suspend fun loadCloud(offset: Int, limit: Int): CloudPage {
        val j = NcmApi.request("/v1/cloud/get", JSONObject().put("limit", limit).put("offset", offset))
        val code = j.optInt("code", -1)
        if (code != 200) { gatewayError = j.optString("msg").ifBlank { "云盘加载失败($code)" }; return CloudPage(emptyList(), null, false, code) }
        val a = j.optJSONArray("data")
        val items = (0 until (a?.length() ?: 0)).mapNotNull { i -> a?.optJSONObject(i)?.let { o ->
            val raw = o.optJSONObject("simpleSong") ?: o
            val song = NcmApi.parseSong(raw).let { s -> s.copy(
                id = s.id.takeIf { it > 0 } ?: o.optLong("songId"),
                title = s.title.ifBlank { o.optString("songName") },
                artist = s.artist.ifBlank { o.optString("artist") },
                album = s.album.ifBlank { o.optString("album") },
            ) }
            CloudSong(song, o.optLong("privateCloudSongId"), o.optLong("songId"), SessionStore.uid, o.optString("fileName"), o.optLong("addTime"))
        } }
        return CloudPage(items, null, j.optBoolean("hasMore"), code, offset + (a?.length() ?: 0))
    }

    private suspend fun editPlaylist(pid: Long, ids: List<Long>, op: String): PlaylistEditOutcome {
        if (ids.isEmpty()) return PlaylistEditOutcome.FAILED
        val j = NcmApi.request("/playlist/manipulate/tracks", JSONObject().put("op", op).put("pid", pid).put("tracks", JSONArray(ids).toString()).put("nointer", false))
        return when (val code = j.optJSONObject("body")?.optInt("code") ?: j.optInt("code")) {
            200 -> PlaylistEditOutcome.APPLIED
            502 -> if (op == "add") PlaylistEditOutcome.ALREADY else PlaylistEditOutcome.FAILED
            else -> { gatewayError = j.optString("msg").ifBlank { "歌单修改失败($code)" }; PlaylistEditOutcome.FAILED }
        }
    }
    data class VipGrowth(val growthPoint: Long, val level: Int)

    data class VipCheckInState(val signedToday: Boolean, val recordId: Long)

    data class VipSignResult(val ok: Boolean, val message: String)

    data class VipMaxScore(val unGetAllScore: Long, val gap: Long)

    data class SearchResult(val songs: List<Song>, val artists: List<ArtistItem>, val albums: List<AlbumItem>, val hasMore: Boolean = false, val total: Int = 0)

    data class DownloadUrlResult(val url: String?, val reason: String? = null)

    data class LyricBundle(
            val lrc: String?,
            val trans: String?,
            val roma: String?,
            val yrc: String? = null,
        )

    data class CloudLikeResult(val ok: Boolean, val privateCloudStored: Boolean)

    internal data class LikedSnapshot(val songs: List<Song>, val complete: Boolean)

    data class CloudPage(
            val songs: List<CloudSong>,
            val cursor: String?,
            val hasMore: Boolean,
            val code: Int,
            val nextOffset: Int? = null,
        )

    enum class PlaylistEditOutcome { APPLIED, ALREADY, FAILED }

    data class AlbumDetail(
            val name: String,
            val coverUrl: String?,
            val songs: List<Song>,
            val subscribed: Boolean = false,
        )

    data class ArtistTracks(val songs: List<Song>, val more: Boolean)

    data class ArtistPage(val artist: ArtistItem, val songs: List<Song>, val firstPage: ArtistTracks? = null)

    data class UserRelationPage(val users: List<FriendInfo>, val more: Boolean)

    data class MsgSendResult(val ok: Boolean, val code: Int, val reason: String?)

    data class FanPage(val posts: List<ArtistPost>, val hasMore: Boolean)

    data class CommentReplies(
            val total: Int,
            val items: List<CommentItem>,
            val hasMore: Boolean = false,
            val nextTime: Long = 0L,
        )

    fun error(): String? = gatewayError ?: NcmApi.error()

    suspend fun scrobble(songId: Long, timeSec: Int, withStart: Boolean = true): Boolean = NcmApi.scrobble(songId, timeSec, withStart)

    suspend fun account(): JSONObject? = NcmApi.account()

    suspend fun ensureUid(): Long = NcmApi.ensureUid()

    suspend fun vipExpire(uid: Long): Long? = NcmApi.vipExpire(uid)

    suspend fun vipGrowth(): VipGrowth? = unsupported("VIP成长值查询")

    suspend fun vipCheckInState(): VipCheckInState? = unsupported("VIP签到状态查询")

    suspend fun vipCheckIn(): VipSignResult = VipSignResult(false, "当前接口版本未提供VIP签到支持")

    suspend fun vipMaxScore(): VipMaxScore? = unsupported("VIP待领取积分查询")

    suspend fun vipClaimAll(): VipSignResult = VipSignResult(false, "当前接口版本未提供VIP积分领取支持")

    suspend fun search(kw: String, limit: Int = 20, offset: Int = 0): SearchResult = NcmApi.search(kw, limit.coerceIn(1, 100), offset.coerceAtLeast(0)).let { SearchResult(it.songs, it.artists, it.albums, it.hasMore, it.total) }

    suspend fun personalizedPlaylists(limit: Int = 12): List<PlaylistItem> = NcmApi.recommendPlaylists(limit)

    suspend fun personalizedNewSongs(limit: Int = 12): List<Song> = NcmApi.recommendNewSongs(limit)

    suspend fun toplists(): List<ToplistItem> = NcmApi.toplist()

    suspend fun searchSongs(kw: String, limit: Int = 10): List<Song> = NcmApi.searchSongs(kw, limit)

    suspend fun searchPlaylists(kw: String, limit: Int = 6): List<PlaylistItem> = NcmApi.searchPlaylists(kw, limit)

    suspend fun songDetail(ids: List<Long>): List<Song> = NcmApi.songDetail(ids)

    suspend fun songArtists(id: Long): List<ArtistItem> = NcmApi.songArtists(id)

    suspend fun songUrl(id: Long, level: String = "standard"): String? = NcmApi.songUrl(id, level)

    suspend fun downloadUrl(id: Long, level: String = "standard"): DownloadUrlResult = NcmApi.downloadUrl(id, level).let { DownloadUrlResult(it.url, it.reason) }

    suspend fun lyricV1(id: Long): LyricBundle = NcmApi.lyricV1(id).let { LyricBundle(it.lrc, it.trans, it.roma, it.yrc) }

    suspend fun lyricV1(song: Song): LyricBundle = lyricV1(song.id)

    suspend fun lyric(id: Long): Pair<String?, String?> = NcmApi.lyric(id)

    suspend fun userDetail(uid: Long): UserDetail? = NcmApi.userDetail(uid)

    suspend fun accountSecuritySummary(): AccountSecuritySummary = AccountSecuritySummary(errors = listOf("当前接口版本不支持设备、绑定及授权管理"))

    suspend fun likeSong(id: Long, like: Boolean): Boolean = NcmApi.likeSong(id, like)

    suspend fun likeCloudSong(id: Long, like: Boolean, cloudUserId: Long): CloudLikeResult = CloudLikeResult(likeSong(id, like), false)

    suspend fun likeList(uid: Long): List<Long>? { val j = request("/song/like/get", JSONObject().put("uid", uid)); val a = j?.optJSONArray("ids") ?: return null; return (0 until a.length()).map { a.optLong(it) } }

    fun noteAlbumSub(id: Long, sub: Boolean) { albumOverrides[id] = sub }

    fun albumSubOverride(id: Long): Boolean? = albumOverrides[id]

    fun notePlaylistSub(pid: Long, sub: Boolean) { playlistOverrides[pid] = sub }

    fun playlistSubOverride(pid: Long): Boolean? = playlistOverrides[pid]

    fun invalidateAlbumSubIds() { albumOverrides.clear() }

    suspend fun isAlbumSubscribed(id: Long): Boolean? = albumOverrides[id] ?: albumSublistOrNull()?.any { it.id == id }

    suspend fun likedSongs(uid: Long): List<Song> = likedSongsOrNull(uid).orEmpty()

    suspend fun likedSongsOrNull(uid: Long): List<Song>? = likedSnapshot(uid)?.songs

    internal suspend fun likedSnapshot(uid: Long): LikedSnapshot? {
        val lists = userPlaylistsOrNull(uid) ?: return null
        val liked = lists.firstOrNull { it.isMine && it.specialType == 5 }
        if (liked != null) {
            val tracks = playlistDetail(liked.id)?.second ?: return null
            return LikedSnapshot(tracks, tracks.size >= liked.trackCount)
        }
        val ids = likeList(uid) ?: return null
        val tracks = songDetail(ids)
        return LikedSnapshot(tracks, tracks.size == ids.size)
    }

    suspend fun cloudSongs(cursor: String? = null, offset: Int = 0, limit: Int = 50): CloudPage = loadCloud(offset, limit)

    suspend fun expandQueryKeys(query: String, limit: Int = 8): List<String> = NcmApi.expandQueryKeys(query, limit)

    suspend fun aliasCandidates(keyword: String, limit: Int = 5): List<Pair<String, List<String>>> = NcmApi.aliasCandidates(keyword, limit)

    suspend fun userRecord(uid: Long, type: Int): List<PlayRecord> = NcmApi.userRecord(uid, type)

    suspend fun songPlayAboutBlocks(songId: Long): JSONArray? = NcmApi.songPlayAboutBlocks(songId)

    suspend fun songBaike(song: Song, uid: Long): SongBaikeData = NcmApi.songBaike(song, uid)

    suspend fun comments(songId: Long, offset: Int, limit: Int = 20): Pair<List<CommentItem>, List<CommentItem>>? = NcmApi.comments(songId, offset, limit)

    suspend fun searchHot(): List<HotSearch> = NcmApi.searchHot()

    suspend fun dailyRecommend(): List<Song> = NcmApi.dailyRecommend()

    suspend fun personalFM(): List<Song> = NcmApi.personalFM()

    suspend fun fmBatch(rounds: Int = 3): List<Song> = NcmApi.fmBatch(rounds)

    suspend fun roomSeedSongs(count: Int = 5): List<Song> = NcmApi.roomSeedSongs(count)

    suspend fun heartModeList(seedSongId: Long, count: Int = 30): List<Song> = NcmApi.heartModeList(seedSongId, count)

    suspend fun localRcmdPool(seedSongId: Long, exclude: Set<Long>, want: Int = 10): List<Song> = (heartModeList(seedSongId, want) + personalFM()).distinctBy { it.id }.filter { it.id !in exclude }.take(want)

    suspend fun userPlaylists(uid: Long): List<PlaylistItem> = userPlaylistsOrNull(uid).orEmpty()

    suspend fun userPlaylistsOrNull(uid: Long): List<PlaylistItem>? = loadUserPlaylists(uid)

    suspend fun playlistDetail(id: Long): Pair<PlaylistItem, List<Song>>? = NcmApi.playlistDetail(id)

    suspend fun playlistSublist(limit: Int = 100, offset: Int = 0): List<PlaylistItem> = userPlaylists(ensureUid()).filter { it.subscribed }.drop(offset).take(limit)

    suspend fun createPlaylist(name: String): Long? = NcmApi.createPlaylist(name)

    suspend fun addToPlaylist(pid: Long, trackIds: List<Long>): PlaylistEditOutcome = editPlaylist(pid, trackIds, "add")

    suspend fun addToPlaylist(pid: Long, trackId: Long): PlaylistEditOutcome = addToPlaylist(pid, listOf(trackId))

    suspend fun removeFromPlaylist(pid: Long, trackIds: List<Long>): PlaylistEditOutcome = editPlaylist(pid, trackIds, "del")

    suspend fun subPlaylist(pid: Long, sub: Boolean): Boolean { val ok = if (sub) NcmApi.subscribePlaylist(pid) else NcmApi.unsubscribePlaylist(pid); if (ok) notePlaylistSub(pid, sub); return ok }

    suspend fun albumDetail(id: Long): AlbumDetail? = NcmApi.albumDetail(id)?.let { AlbumDetail(it.first, it.second, it.third, isAlbumSubscribed(id) == true) }

    suspend fun subAlbum(id: Long, sub: Boolean): Boolean { val ok = request(if (sub) "/album/sub" else "/album/unsub", JSONObject().put("id", id)) != null; if (ok) noteAlbumSub(id, sub); return ok }

    suspend fun artistSongPage(id: Long, newest: Boolean, page: Int): ArtistTracks? {
        val j = request("/v1/artist/songs", JSONObject().put("id", id).put("order", if (newest) "time" else "hot").put("limit", 50).put("offset", page.coerceAtLeast(0) * 50)) ?: return null
        return ArtistTracks(parseSongs(j.optJSONArray("songs")), j.optBoolean("more"))
    }

    suspend fun artistHot(id: Long): ArtistPage? = NcmApi.artistHot(id)?.let { ArtistPage(it.artist, it.songs) }

    suspend fun artistAlbums(id: Long): List<AlbumItem> = NcmApi.artistAlbums(id)

    suspend fun albumSublist(limit: Int = 100, offset: Int = 0): List<AlbumItem> = NcmApi.albumSublist(limit, offset)

    suspend fun albumSublistOrNull(): List<AlbumItem>? = loadAlbums()

    suspend fun artistSub(id: Long, sub: Boolean): Boolean = NcmApi.artistSub(id, sub)

    suspend fun artistFollowed(id: Long): Boolean = NcmApi.artistFollowed(id)

    suspend fun friends(uid: Long): List<FriendInfo> = NcmApi.friends(uid)

    suspend fun userRelation(
        uid: Long,
        fans: Boolean,
        offset: Int,
        limit: Int = 30,
    ): UserRelationPage? {
        val j = request(if (fans) "/user/getfolloweds/$uid" else "/user/getfollows/$uid", JSONObject().put("limit", limit).put("offset", offset)) ?: return null
        val a = j.optJSONArray(if (fans) "followeds" else "follow") ?: j.optJSONObject("follow")?.optJSONArray("users")
        return UserRelationPage((0 until (a?.length() ?: 0)).mapNotNull { a?.optJSONObject(it)?.let { o -> FriendInfo(o.optLong("userId"), o.optString("nickname"), o.optString("avatarUrl")) } }, j.optBoolean("more"))
    }

    suspend fun artistMsgSessions(): List<ChatSession>? = msgSessions()?.filter { it.isArtist }

    suspend fun kickDevice(deviceKey: String): Boolean { unsupported<Unit>("设备移除"); return false }

    suspend fun msgSessions(limit: Int = 30): List<ChatSession>? = NcmApi.msgSessions(limit)

    suspend fun msgHistory(uid: Long, before: Long = 0L, limit: Int = 30): List<ChatMessage>? = NcmApi.msgHistory(uid, before, limit)

    suspend fun msgMarkRead(uid: Long): Boolean = request("/msg/private/read", JSONObject().put("userId", uid)) != null

    suspend fun msgSendDetailed(uid: Long, text: String): MsgSendResult = msgSendCode(uid, text).let { MsgSendResult(it == 200, it, if (it == 200) null else "发送失败($it)") }

    suspend fun msgSend(uid: Long, text: String): Boolean = NcmApi.msgSend(uid, text)

    suspend fun msgSendCode(uid: Long, text: String): Int = NcmApi.msgSendCode(uid, text)

    suspend fun msgSendSong(uid: Long, songId: Long, msg: String = ""): Boolean = NcmApi.msgSendSong(uid, songId, msg)

    suspend fun shareSongToDetailed(uid: Long, song: Song): MsgSendResult = shareSongTo(uid, song).let { MsgSendResult(it, if (it) 200 else -1, if (it) null else error()) }

    suspend fun shareSongTo(uid: Long, song: Song): Boolean = NcmApi.shareSongTo(uid, song)

    suspend fun artistDynamic(artistId: Long, limit: Int = 30, restart: Boolean = false): FanPage? = NcmApi.artistDynamic(artistId, limit, restart)?.let { FanPage(it.posts, it.hasMore) }

    suspend fun artistCircleEntrance(artistId: Long): JSONObject? = NcmApi.artistCircleEntrance(artistId)

    suspend fun likeEvent(threadId: String, like: Boolean): Boolean = NcmApi.likeEvent(threadId, like)

    suspend fun likeComment(threadId: String, commentId: Long, like: Boolean): Boolean = NcmApi.likeComment(threadId, commentId, like)

    const val DIAG_ON: Boolean = false

    suspend fun diagCommentLike(songId: Long) { if (DIAG_ON) NcmApi.diagCommentLike(songId) }

    suspend fun commentsByThread(
        threadId: String,
        offset: Int,
        limit: Int = 20,
    ): Pair<List<CommentItem>, List<CommentItem>>? = NcmApi.commentsByThread(threadId, offset, limit)

    suspend fun commentReplies(
        threadId: String,
        commentId: Long,
        limit: Int = 20,
        time: Long = 0L,
    ): CommentReplies = NcmApi.commentReplies(threadId, commentId, limit, time).let { CommentReplies(it.total, it.items, it.items.size >= limit, it.nextTime) }

    suspend fun addComment(
        threadId: String,
        resourceId: Long,
        resourceType: Int,
        content: String,
        replyCommentId: Long = 0L,
    ): Boolean = NcmApi.addComment(threadId, resourceId, resourceType, content, replyCommentId)

}
