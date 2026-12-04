package tv.own.owntv.core.tv

import tv.own.owntv.core.brand.AppIconSwitcher
import tv.own.owntv.core.epg.displayLogoUrl
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import androidx.tvprovider.media.tv.PreviewChannel
import androidx.tvprovider.media.tv.PreviewChannelHelper
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.R
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.i18n.AppLocale
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.ProgressDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.TvProviderProgramDao
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.TvProviderProgramEntity
import tv.own.owntv.core.launcher.LauncherContinuationItem
import tv.own.owntv.core.launcher.LauncherContinuationKind
import tv.own.owntv.core.launcher.LauncherDeepLink
import tv.own.owntv.core.launcher.LauncherRecommendationPlanner
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.settings.SettingsRepository
import java.security.MessageDigest
import java.util.Locale

/** Mirrors the app's continue-watching state into Android TV provider rows. */
// androidx.tvprovider's PreviewChannel/PreviewProgram/WatchNextProgram builders are the documented,
// intended public API for the launcher rows, but their `Builder` supertypes carry @RestrictTo, so
// every call here is flagged. Nothing in this file reaches into a genuinely internal API.
@SuppressLint("RestrictedApi")
class TvHomeRepository(
    private val context: Context,
    private val sourceDao: SourceDao,
    private val channelDao: ChannelDao,
    private val movieDao: MovieDao,
    private val seriesDao: SeriesDao,
    private val progressDao: ProgressDao,
    private val tvProviderProgramDao: TvProviderProgramDao,
    private val customize: CustomizationStore,
    private val settings: SettingsRepository,
    private val launcherPlanner: LauncherRecommendationPlanner,
    private val localeStore: LocaleStore,
    private val liveLogoPosterArt: LiveLogoPosterArt,
    private val epgDao: tv.own.owntv.core.database.dao.EpgDao,
    private val programmeArt: tv.own.owntv.core.metadata.ProgrammeArtResolver,
) {
    private val resolver: ContentResolver get() = context.contentResolver
    private val channelHelper = PreviewChannelHelper(context)
    private val mutex = Mutex()
    @Volatile private var pruned = false

    companion object {
        private const val TAG = "OwnTVHome"
        private const val WATCH_NEXT_PUBLISH_INTERVAL_MS = 60_000L
        private const val RECENT_LIVE_MAX_ITEMS = 10
        private const val RECENT_LIVE_REFRESH_INTERVAL_MS = 5_000L
        private const val RECENT_LIVE_CHANNEL_GROUP_ID = 0L
        private const val RECENT_LIVE_CHANNEL_STABLE_KEY = "recent-live"
        private const val FANART_LOOKUP_TIMEOUT_MS = 4_000L
    }

    private fun logD(message: String) {
        Log.d(TAG, message)
    }

    private fun logW(message: String, tr: Throwable? = null) {
        if (tr == null) Log.w(TAG, message) else Log.w(TAG, message, tr)
    }

    private fun TvProviderProgramEntity.describe(): String =
        "providerId=${providerProgramId ?: -1} surface=$surface mediaType=$mediaType groupId=$groupId targetItemId=$targetItemId lastPositionMs=$lastPositionMs durationMs=$durationMs lastPublishedAt=$lastPublishedAt"

    suspend fun refreshProfile(profileId: Long, allowBrowsableRequest: Boolean = false) = withContext(Dispatchers.IO) {
        if (profileId < 0) return@withContext
        val enabled = settings.androidTvHomeEnabled.first()
        logD("refreshProfile profile=$profileId enabled=$enabled allowBrowsable=$allowBrowsableRequest")
        if (!enabled) {
            RecentLiveRefreshWorker.cancel(context)
            logD("refreshProfile profile=$profileId clearing platform rows because Android TV home is disabled")
            clearProfile(profileId)
            return@withContext
        }
        RecentLiveRefreshWorker.schedule(context)
        mutex.withLock {
            logD("refreshProfile profile=$profileId publishing Watch Next and Recent Live rows")
            refreshWatchNextLocked(profileId)
            refreshRecentLiveLocked(profileId, allowBrowsableRequest)
        }
        logD("refreshProfile profile=$profileId done")
    }

    suspend fun clearProfile(profileId: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val rows = tvProviderProgramDao.getAllForProfile(profileId)
            logD("clearProfile profile=$profileId rows=${rows.size}")
            rows.forEach { deletePlatformRow(it) }
            tvProviderProgramDao.deleteForProfile(profileId)
        }
        logD("clearProfile profile=$profileId done")
    }

    suspend fun publishMovieProgress(profileId: Long, movieId: Long, positionMs: Long, durationMs: Long) = withContext(Dispatchers.IO) {
        val enabled = settings.androidTvHomeEnabled.first()
        if (profileId < 0 || !enabled || !settings.savesHistory(profileId, MediaType.MOVIE)) {
            logD("publishMovieProgress skip profile=$profileId enabled=$enabled movieId=$movieId positionMs=$positionMs durationMs=$durationMs")
            return@withContext
        }
        logD("publishMovieProgress profile=$profileId movieId=$movieId positionMs=$positionMs durationMs=$durationMs")
        mutex.withLock { syncMovie(profileId, movieId, positionMs, durationMs) }
    }

    suspend fun publishEpisodeProgress(profileId: Long, episodeId: Long, positionMs: Long, durationMs: Long) = withContext(Dispatchers.IO) {
        val enabled = settings.androidTvHomeEnabled.first()
        if (profileId < 0 || !enabled || !settings.savesHistory(profileId, MediaType.EPISODE)) {
            logD("publishEpisodeProgress skip profile=$profileId enabled=$enabled episodeId=$episodeId positionMs=$positionMs durationMs=$durationMs")
            return@withContext
        }
        logD("publishEpisodeProgress profile=$profileId episodeId=$episodeId positionMs=$positionMs durationMs=$durationMs")
        mutex.withLock { syncEpisode(profileId, episodeId, positionMs, durationMs) }
    }

    suspend fun refreshRecentLive(profileId: Long, allowBrowsableRequest: Boolean = false, force: Boolean = false) = withContext(Dispatchers.IO) {
        val enabled = settings.androidTvHomeEnabled.first()
        if (profileId < 0 || !enabled) {
            logD("refreshRecentLive skip profile=$profileId enabled=$enabled allowBrowsable=$allowBrowsableRequest")
            return@withContext
        }
        logD("refreshRecentLive profile=$profileId allowBrowsable=$allowBrowsableRequest")
        mutex.withLock { refreshRecentLiveLocked(profileId, allowBrowsableRequest, force) }
    }

    private suspend fun refreshWatchNextLocked(profileId: Long) {
        val desired = launcherPlanner.buildContinuationItems(profileId)
        val desiredKeys = desired.map { it.stableKey }.toSet()
        val existing = tvProviderProgramDao.getAllForProfile(profileId)
        logD("refreshWatchNext profile=$profileId desired=${desired.size} existing=${existing.size}")
        for (row in existing) {
            if (row.surface != TvProviderSurface.WATCH_NEXT) continue
            if (row.key() !in desiredKeys) {
                logD("refreshWatchNext deleting stale ${row.describe()}")
                deletePlatformRow(row)
                tvProviderProgramDao.delete(profileId, row.surface, row.mediaType, row.groupId)
            }
        }
        for (item in desired) {
            syncContinuationItem(profileId, item)
        }
    }

    private suspend fun syncContinuationItem(profileId: Long, item: LauncherContinuationItem, force: Boolean = true) {
        when (item.kind) {
            LauncherContinuationKind.MOVIE -> syncMovie(profileId, item.sourceItemId, item.positionMs, item.durationMs, force)
            LauncherContinuationKind.EPISODE -> {
                val progress = progressDao.get(profileId, MediaType.EPISODE, item.sourceItemId) ?: return
                syncEpisode(profileId, item.sourceItemId, progress.positionMs, progress.durationMs, force)
            }
            LauncherContinuationKind.LIVE -> Unit
        }
    }

    private suspend fun refreshRecentLiveLocked(profileId: Long, allowBrowsableRequest: Boolean, force: Boolean = false) {
        val customizations = customize.observe(profileId, MediaType.LIVE).first()
        val channelRow = ensureRecentLiveChannel(profileId, allowBrowsableRequest)
        if (!pruned) { pruned = true; pruneRecentLiveChannels() } // glcn: once per run
        val channelId = channelRow.providerProgramId ?: return
        val now = System.currentTimeMillis()
        if (!force && now - channelRow.lastPublishedAt < RECENT_LIVE_REFRESH_INTERVAL_MS) return

        val liveSourceIds = sourceDao.observeForProfile(profileId).first()
            .filter { it.syncLive }
            .map { it.id }
            .toSet()
        val recentChannels = channelDao.recentlyWatched(profileId, RECENT_LIVE_MAX_ITEMS * 2).first()
            .filter { it.sourceId in liveSourceIds }
            .filter { !isHidden(customizations, it) }
            .filter { launcherPlanner.isCategoryVisibleToProfile(profileId, it.categoryId) }
            .distinctBy { it.id }
            .take(RECENT_LIVE_MAX_ITEMS)
        val existingRows = tvProviderProgramDao.getForSurface(profileId, TvProviderSurface.RECENT_LIVE)
            .filter { it.groupId != RECENT_LIVE_CHANNEL_GROUP_ID }
        logD(
            "refreshRecentLive profile=$profileId channelId=$channelId recent=${recentChannels.size} " +
                "sourceCount=${liveSourceIds.size} existing=${existingRows.size}",
        )

        val desiredKeys = recentChannels.map { launcherPlanner.liveStableKey(it) }.toSet()

        for (row in existingRows) {
            if (row.groupId !in desiredKeys) {
                deletePlatformRow(row)
                tvProviderProgramDao.delete(profileId, row.surface, row.mediaType, row.groupId)
            }
        }

        val fanarts = ArrayList<Uri>()
        var nextProgrammeEnd = Long.MAX_VALUE
        recentChannels.forEachIndexed { index, channel ->
            val stableKey = launcherPlanner.liveStableKey(channel)
            val row = tvProviderProgramDao.find(profileId, TvProviderSurface.RECENT_LIVE, MediaType.LIVE, stableKey)
                ?: TvProviderProgramEntity(
                    profileId = profileId,
                    surface = TvProviderSurface.RECENT_LIVE,
                    mediaType = MediaType.LIVE,
                    groupId = stableKey,
                    targetItemId = channel.id,
                )
            val onAir = publishRecentLiveProgram(profileId, channelId, channel, row, index, customizations, now)
            onAir?.fanart?.let { fanarts += it }
            onAir?.endMs?.takeIf { it > now }?.let { if (it < nextProgrammeEnd) nextProgrammeEnd = it }
        }
        // glcn: refresh the row right after the first programme in it ends, so the card moves to what airs next
        // without waiting for the periodic refresh.
        if (nextProgrammeEnd != Long.MAX_VALUE) RecentLiveRefreshWorker.scheduleAt(context, nextProgrammeEnd)

        tvProviderProgramDao.upsert(channelRow.copy(lastPublishedAt = now, lastEngagementAt = now))
        logD("refreshRecentLive profile=$profileId updated channel bookkeeping")

        // Logos not fitted yet were published with their own URL; fit them in the background and
        // publish the row once more when they are ready. Never while the row above was being written.
        val arts = recentChannels.mapNotNull { safeLiveArtUri(it.displayLogoUrl) }
        val republish: suspend () -> Unit = {
            if (settings.androidTvHomeEnabled.first()) {
                mutex.withLock { refreshRecentLiveLocked(profileId, allowBrowsableRequest = false, force = true) }
            }
        }
        liveLogoPosterArt.prepare(arts, TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9, onReady = republish)
        // glcn: the square logo (the card's badge) and the fanart as local files too, served by
        // LiveLogoArtProvider, for launchers that have no network of their own.
        liveLogoPosterArt.prepare(arts, TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_1_1, onReady = republish)
        liveLogoPosterArt.prepare(fanarts, TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9, cover = true, onReady = republish)
    }

    private suspend fun syncMovie(profileId: Long, movieId: Long, positionMs: Long, durationMs: Long, force: Boolean = false) {
        val movie = movieDao.getById(movieId) ?: return
        if (!launcherPlanner.isVisibleToProfile(profileId, movie.sourceId, MediaType.MOVIE)) {
            logD("syncMovie skip hidden profile=$profileId movieId=$movieId sourceId=${movie.sourceId}")
            return
        }

        val groupId = launcherPlanner.movieStableKeyHash(movie)
        val existing = tvProviderProgramDao.find(profileId, TvProviderSurface.WATCH_NEXT, MediaType.MOVIE, groupId)
        if (!launcherPlanner.isCategoryVisibleToProfile(profileId, movie.categoryId)) {
            deleteExisting(profileId, existing, MediaType.MOVIE, groupId)
            return
        }
        if (CustomizeKeys.movie(movie) in customize.observe(profileId, MediaType.MOVIE).first().hiddenItems) {
            logD("syncMovie skip user-hidden profile=$profileId movieId=$movieId groupId=$groupId")
            deleteExisting(profileId, existing, MediaType.MOVIE, groupId)
            return
        }
        val eligible = launcherPlanner.eligibleForWatchNext(positionMs, durationMs)
        logD(
            "syncMovie profile=$profileId movieId=$movieId groupId=$groupId existing=${existing?.providerProgramId ?: -1} " +
                "eligible=$eligible force=$force",
        )

        if (!eligible) {
            logD("syncMovie delete profile=$profileId movieId=$movieId groupId=$groupId reason=ineligible")
            deleteExisting(profileId, existing, MediaType.MOVIE, groupId)
            return
        }

        val row = persistableRow(
            existing = existing,
            profileId = profileId,
            mediaType = MediaType.MOVIE,
            groupId = groupId,
            targetItemId = movie.id,
            positionMs = positionMs,
            durationMs = durationMs,
        )
        if (!force && !shouldPublish(existing, row.targetItemId, positionMs, durationMs)) return
        upsertWatchNext(movie, row)
    }

    private suspend fun syncEpisode(profileId: Long, episodeId: Long, positionMs: Long, durationMs: Long, force: Boolean = false) {
        val episode = seriesDao.getEpisodeById(episodeId) ?: return
        val show = seriesDao.getSeriesById(episode.seriesId) ?: return
        if (!launcherPlanner.isVisibleToProfile(profileId, show.sourceId, MediaType.SERIES)) {
            logD("syncEpisode skip hidden profile=$profileId episodeId=$episodeId showId=${show.id} sourceId=${show.sourceId}")
            return
        }

        val episodes = launcherPlanner.orderedEpisodes(show.id)
        val currentIndex = episodes.indexOfFirst { it.id == episode.id }
        val isComplete = launcherPlanner.isCompleted(positionMs, durationMs)
        val currentGroupId = launcherPlanner.episodeStableKeyHash(show, episode)
        val existingCurrent = tvProviderProgramDao.find(profileId, TvProviderSurface.WATCH_NEXT, MediaType.EPISODE, currentGroupId)
        if (!launcherPlanner.isCategoryVisibleToProfile(profileId, show.categoryId)) {
            deleteExisting(profileId, existingCurrent, MediaType.EPISODE, currentGroupId)
            return
        }
        if (CustomizeKeys.series(show) in customize.observe(profileId, MediaType.SERIES).first().hiddenItems) {
            logD("syncEpisode skip user-hidden profile=$profileId episodeId=$episodeId showId=${show.id}")
            deleteExisting(profileId, existingCurrent, MediaType.EPISODE, currentGroupId)
            return
        }
        val eligible = launcherPlanner.eligibleForWatchNext(positionMs, durationMs)
        logD(
            "syncEpisode profile=$profileId episodeId=$episodeId showId=${show.id} groupId=$currentGroupId existing=${existingCurrent?.providerProgramId ?: -1} " +
                "eligible=$eligible complete=$isComplete currentIndex=$currentIndex force=$force",
        )
        if (!isComplete && !eligible) {
            logD("syncEpisode delete profile=$profileId episodeId=$episodeId groupId=$currentGroupId reason=ineligible")
            deleteExisting(profileId, existingCurrent, MediaType.EPISODE, currentGroupId)
            return
        }
        if (isComplete && currentIndex == episodes.lastIndex) {
            logD("syncEpisode delete profile=$profileId episodeId=$episodeId groupId=$currentGroupId reason=show-complete-last-episode")
            deleteExisting(profileId, existingCurrent, MediaType.EPISODE, currentGroupId)
            return
        }
        val targetCandidate: EpisodeEntity? = if (isComplete && currentIndex >= 0) {
            episodes.getOrNull(currentIndex + 1)
        } else {
            episode
        }
        val target = targetCandidate ?: run {
            deleteExisting(profileId, existingCurrent, MediaType.EPISODE, currentGroupId)
            return
        }

        val row = persistableRow(
            existing = existingCurrent,
            profileId = profileId,
            mediaType = MediaType.EPISODE,
            groupId = currentGroupId,
            targetItemId = target.id,
            positionMs = if (isComplete) 0L else positionMs,
            durationMs = if (isComplete) (target.durationSecs?.times(1000L) ?: durationMs) else durationMs,
        )
        if (!force && !shouldPublish(existingCurrent, row.targetItemId, positionMs, durationMs)) return
        val watchNextType = if (isComplete && target.id != episode.id) {
            TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
        } else {
            TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
        }
        logD(
            "syncEpisode publish profile=$profileId episodeId=$episodeId targetId=${target.id} watchNextType=$watchNextType " +
                "row=${row.describe()}",
        )
        upsertWatchNext(show, target, row, watchNextType, launcherPlanner.episodeStableKey(show, episode))
    }

    private suspend fun upsertWatchNext(movie: MovieEntity, row: TvProviderProgramEntity) {
        val stableKey = launcherPlanner.movieStableKey(movie)
        val program = WatchNextProgram.Builder()
            .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
            .setType(TvContractCompat.PreviewProgramColumns.TYPE_MOVIE)
            .setTitle(movie.name)
            .setDescription(movie.year?.toString() ?: renderContext().getString(R.string.launcher_movie_type))
            .setPosterArtUri(safeMediaArtUri(movie.posterUrl))
            .setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_MOVIE_POSTER)
            .setLastPlaybackPositionMillis(safeMillisToInt(row.lastPositionMs))
            .setDurationMillis(safeMillisToInt(row.durationMs))
            .setInternalProviderId(platformInternalId(TvProviderSurface.WATCH_NEXT, row.profileId, MediaType.MOVIE, stableKey))
            .setIntent(Intent(Intent.ACTION_VIEW, LauncherDeepLink.Movie(movie.sourceId, movie.remoteId, movie.name).toUri()))
            .setLastEngagementTimeUtcMillis(System.currentTimeMillis())
            .build()
        logD("persistWatchNext movie profile=${row.profileId} stableKey=$stableKey row=${row.describe()}")
        persistProgram(row, program)
    }

    private suspend fun upsertWatchNext(
        show: SeriesEntity,
        episode: EpisodeEntity,
        row: TvProviderProgramEntity,
        watchNextType: Int,
        rowStableKey: String,
    ) {
        val renderContext = renderContext()
        val program = WatchNextProgram.Builder()
            .setWatchNextType(watchNextType)
            .setType(TvContractCompat.PreviewProgramColumns.TYPE_TV_EPISODE)
            .setTitle(episode.name.ifBlank { show.name })
            .setDescription(buildList {
                add(show.name)
                add(renderContext.getString(R.string.player_season_number, episode.seasonNumber))
                if (episode.episodeNumber > 0) add(renderContext.getString(R.string.launcher_episode_number, episode.episodeNumber))
            }.joinToString(renderContext.getString(R.string.player_metadata_separator)))
            .setPosterArtUri(safeMediaArtUri(show.posterUrl))
            .setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_MOVIE_POSTER)
            .setLastPlaybackPositionMillis(safeMillisToInt(row.lastPositionMs))
            .setDurationMillis(safeMillisToInt(row.durationMs))
            .setInternalProviderId(platformInternalId(TvProviderSurface.WATCH_NEXT, row.profileId, MediaType.EPISODE, rowStableKey))
            .setIntent(
                Intent(
                    Intent.ACTION_VIEW,
                    LauncherDeepLink.Episode(
                        seriesSourceId = show.sourceId,
                        seriesRemoteId = show.remoteId,
                        seriesName = show.name,
                        episodeRemoteId = episode.remoteId,
                        season = episode.seasonNumber,
                        episode = episode.episodeNumber,
                    ).toUri(),
                ),
            )
            .setLastEngagementTimeUtcMillis(System.currentTimeMillis())
            .build()
        logD("persistWatchNext episode profile=${row.profileId} row=${row.describe()} watchNextType=$watchNextType")
        persistProgram(row, program)
    }

    private suspend fun persistProgram(row: TvProviderProgramEntity, program: WatchNextProgram) {
        val programId = row.providerProgramId
        if (programId != null) {
            val updated = runCatching {
                resolver.update(TvContractCompat.buildWatchNextProgramUri(programId), program.toContentValues(), null, null)
            }.onFailure { t ->
                logW("persistWatchNext update failed profile=${row.profileId} programId=$programId row=${row.describe()}", t)
            }.getOrNull() ?: return
            logD("persistWatchNext update profile=${row.profileId} programId=$programId updated=$updated row=${row.describe()}")
            if (updated == 0) {
                insertProgram(row, program)
            } else {
                tvProviderProgramDao.upsert(row.copy(lastPublishedAt = System.currentTimeMillis(), lastEngagementAt = System.currentTimeMillis()))
            }
        } else {
            insertProgram(row, program)
        }
    }

    private suspend fun insertProgram(row: TvProviderProgramEntity, program: WatchNextProgram) {
        val uri = runCatching { resolver.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, program.toContentValues()) }
            .onFailure { t ->
                logW("persistWatchNext insert failed profile=${row.profileId} row=${row.describe()}", t)
            }
            .getOrNull()
        if (uri == null) {
            logW("persistWatchNext insert returned null profile=${row.profileId} row=${row.describe()}")
            return
        }
        val providerId = ContentUris.parseId(uri)
        logD("persistWatchNext insert profile=${row.profileId} programId=$providerId row=${row.describe()}")
        tvProviderProgramDao.upsert(
            row.copy(
                providerProgramId = providerId,
                lastPublishedAt = System.currentTimeMillis(),
                lastEngagementAt = System.currentTimeMillis(),
            ),
        )
    }

    private suspend fun deleteExisting(profileId: Long, existing: TvProviderProgramEntity?, mediaType: MediaType, groupId: Long) {
        existing?.let { deletePlatformRow(it) }
        tvProviderProgramDao.delete(profileId, TvProviderSurface.WATCH_NEXT, mediaType, groupId)
    }

    private suspend fun deletePlatformRow(row: TvProviderProgramEntity) {
        row.providerProgramId?.let {
            runCatching {
                when (row.surface) {
                    TvProviderSurface.WATCH_NEXT -> resolver.delete(TvContractCompat.buildWatchNextProgramUri(it), null, null)
                    TvProviderSurface.RECENT_LIVE -> {
                        if (row.groupId == RECENT_LIVE_CHANNEL_GROUP_ID) channelHelper.deletePreviewChannel(it)
                        else channelHelper.deletePreviewProgram(it)
                    }
                }
            }
        }
    }

    private suspend fun ensureRecentLiveChannel(profileId: Long, allowBrowsableRequest: Boolean): TvProviderProgramEntity {
        val existing = tvProviderProgramDao.find(profileId, TvProviderSurface.RECENT_LIVE, MediaType.LIVE, RECENT_LIVE_CHANNEL_GROUP_ID)
        val now = System.currentTimeMillis()
        if (existing?.providerProgramId != null) {
            val current = runCatching { channelHelper.getPreviewChannel(existing.providerProgramId) }
                .getOrElse { t ->
                    logW("ensureRecentLiveChannel read failed profile=$profileId channelId=${existing.providerProgramId}", t)
                    null
                }
            if (current != null) {
                val desired = buildRecentLiveChannel(profileId)
                if (current.hasAnyUpdatedValues(desired)) {
                    logD("ensureRecentLiveChannel update profile=$profileId channelId=${existing.providerProgramId} allowBrowsable=$allowBrowsableRequest")
                    runCatching { channelHelper.updatePreviewChannel(existing.providerProgramId, desired) }
                }
                if (allowBrowsableRequest && !current.isBrowsable()) {
                    logD("ensureRecentLiveChannel requestBrowsable profile=$profileId channelId=${existing.providerProgramId}")
                    runCatching { TvContractCompat.requestChannelBrowsable(context, existing.providerProgramId) }
                }
                logD("ensureRecentLiveChannel reuse profile=$profileId channelId=${existing.providerProgramId}")
                return existing
            }
            logW("ensureRecentLiveChannel existing row missing from platform profile=$profileId providerId=${existing.providerProgramId}")
        }

        val channel = buildRecentLiveChannel(profileId)
        val ownChannelCount = runCatching { channelHelper.getAllChannels().count { it.packageName == context.packageName } }
            .getOrDefault(0)
        val channelId = runCatching {
            if (ownChannelCount == 0) channelHelper.publishDefaultChannel(channel)
            else {
                val published = channelHelper.publishChannel(channel)
                if (allowBrowsableRequest && published > 0) {
                    runCatching { TvContractCompat.requestChannelBrowsable(context, published) }
                }
                published
            }
        }.getOrElse { -1L }
        logD("ensureRecentLiveChannel publish profile=$profileId ownChannelCount=$ownChannelCount allowBrowsable=$allowBrowsableRequest result=$channelId")
        if (channelId <= 0L) {
            logW("ensureRecentLiveChannel publish failed profile=$profileId result=$channelId")
            return existing ?: TvProviderProgramEntity(
                profileId = profileId,
                surface = TvProviderSurface.RECENT_LIVE,
                mediaType = MediaType.LIVE,
                groupId = RECENT_LIVE_CHANNEL_GROUP_ID,
                targetItemId = 0L,
                providerProgramId = null,
                lastPublishedAt = 0L,
            )
        }

        val row = (existing ?: TvProviderProgramEntity(
            profileId = profileId,
            surface = TvProviderSurface.RECENT_LIVE,
            mediaType = MediaType.LIVE,
            groupId = RECENT_LIVE_CHANNEL_GROUP_ID,
            targetItemId = channelId,
            providerProgramId = channelId,
        )).copy(
            profileId = profileId,
            surface = TvProviderSurface.RECENT_LIVE,
            mediaType = MediaType.LIVE,
            groupId = RECENT_LIVE_CHANNEL_GROUP_ID,
            targetItemId = channelId,
            providerProgramId = channelId,
            lastEngagementAt = now,
            lastPublishedAt = 0L,
        )
        logD("ensureRecentLiveChannel stored profile=$profileId channelId=$channelId row=${row.describe()}")
        tvProviderProgramDao.upsert(row)
        return row
    }

    private suspend fun publishRecentLiveProgram(
        profileId: Long,
        channelId: Long,
        channel: tv.own.owntv.core.database.entity.ChannelEntity,
        row: TvProviderProgramEntity,
        index: Int,
        customizations: SectionCustomizations,
        now: Long,
    ): OnAir? {
        val label = customizations.itemNames[CustomizeKeys.channel(channel)] ?: channel.name
        // glcn: the programme on air now, with its fanart, when the guide has one; otherwise the channel's logo as before.
        val onAir = nowOnAir(channel, customizations, now)
        val art = safeLiveArtUri(channel.displayLogoUrl)
        val fittedArt = art?.let { liveLogoPosterArt.cached(it, TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9) } ?: art
        // glcn: the fanart from the local copy once it is ready (the remote URL until then).
        val localFanart = onAir?.fanart?.let { liveLogoPosterArt.cached(it, TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9, cover = true) }
        val posterArt = localFanart ?: onAir?.fanart ?: fittedArt
        val squareLogo = art?.let { liveLogoPosterArt.cached(it, TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_1_1) }
        val stableKey = launcherPlanner.liveStableKey(channel)
        val stableKeyString = launcherPlanner.liveStableKeyString(channel)
        val program = PreviewProgram.Builder()
            .setChannelId(channelId)
            .setType(TvContractCompat.PreviewProgramColumns.TYPE_CHANNEL)
            // glcn: the programme's title whenever the guide has one (with or without fanart), the channel's name below it.
            .setTitle(onAir?.title ?: label)
            .setDescription(if (onAir != null) label else channelDaoName(channel))
            .setInternalProviderId(platformInternalId(TvProviderSurface.RECENT_LIVE, profileId, MediaType.LIVE, stableKeyString))
            .setIntent(Intent(Intent.ACTION_VIEW, LauncherDeepLink.Live(channel.sourceId, channel.remoteId, channel.name).toUri()))
            .setWeight(RECENT_LIVE_MAX_ITEMS - index)
            .apply { if (posterArt != null) setPosterArtUri(posterArt) }
            .apply { if (posterArt != null) setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9) }
            // glcn: the channel's own logo and the programme's times, so a launcher can draw the badge and the progress bar.
            .apply { if (squareLogo != null) setLogoUri(squareLogo) }
            .apply {
                if (onAir?.startMs != null && onAir.endMs != null) {
                    setStartTimeUtcMillis(onAir.startMs)
                    setEndTimeUtcMillis(onAir.endMs)
                }
            }
            .build()
        logD("persistRecentLive profile=$profileId channelId=$channelId index=$index label=$label row=${row.describe()}")
        persistRecentLiveProgram(row, program, stableKey)
        return onAir
    }

    /** glcn: [startMs]/[endMs] in display time (the channel's EPG shift applied), null when the guide gives none. */
    private class OnAir(val title: String, val fanart: Uri?, val startMs: Long? = null, val endMs: Long? = null)

    /** The programme airing now on [channel] and its wide picture; null when the guide has nothing for it. */
    private suspend fun nowOnAir(
        channel: tv.own.owntv.core.database.entity.ChannelEntity,
        customizations: SectionCustomizations,
        now: Long,
    ): OnAir? {
        val key = tv.own.owntv.core.live.epgKeyOf(channel, customizations) ?: return null
        val shift = tv.own.owntv.core.epg.EpgShift.minutesFor(customizations, channel, settings.epgOffsetMinutes.first())
        val programme = runCatching { epgDao.nowPlaying(key, tv.own.owntv.core.epg.EpgShift.toStored(now, shift)) }.getOrNull() ?: return null
        val title = programme.title.trim().takeIf { it.isNotEmpty() } ?: return null
        val image = programme.imageUrl?.trim()?.takeIf { it.isNotEmpty() }
        val url = withTimeoutOrNull(FANART_LOOKUP_TIMEOUT_MS) {
            runCatching {
                // The feed's own picture; a film's or series' wide TMDB picture replaces it when the guide says what it is.
                (image?.let { programmeArt.landscapeFor(it) } ?: image)
                    ?: programmeArt.infoFor(programme)?.backdropUrl
            }.getOrNull()
        }
        val shiftMs = shift * 60_000L
        val start = programme.startMs.takeIf { it > 0 }?.plus(shiftMs)
        val end = programme.stopMs.takeIf { it > programme.startMs }?.plus(shiftMs)
        return OnAir(title, safeLiveArtUri(url), start, end)
    }

    private suspend fun persistRecentLiveProgram(row: TvProviderProgramEntity, program: PreviewProgram, stableKey: Long) {
        val existing = row.providerProgramId
        if (existing != null) {
            val updated = runCatching {
                resolver.update(TvContractCompat.buildPreviewProgramUri(existing), program.toContentValues(), null, null)
            }.onFailure { t ->
                logW("persistRecentLive update failed profile=${row.profileId} programId=$existing row=${row.describe()}", t)
            }.getOrNull() ?: return
            logD("persistRecentLive update profile=${row.profileId} programId=$existing updated=$updated row=${row.describe()}")
            if (updated == 0) {
                insertRecentLiveProgram(row, program, stableKey)
            } else {
                tvProviderProgramDao.upsert(row.copy(lastPublishedAt = System.currentTimeMillis(), lastEngagementAt = System.currentTimeMillis(), groupId = stableKey))
            }
        } else {
            insertRecentLiveProgram(row, program, stableKey)
        }
    }

    private suspend fun insertRecentLiveProgram(row: TvProviderProgramEntity, program: PreviewProgram, stableKey: Long) {
        val uri = runCatching { resolver.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, program.toContentValues()) }
            .onFailure { t ->
                logW("persistRecentLive insert failed profile=${row.profileId} row=${row.describe()}", t)
            }
            .getOrNull()
        if (uri == null) {
            logW("persistRecentLive insert returned null profile=${row.profileId} row=${row.describe()}")
            return
        }
        val providerId = ContentUris.parseId(uri)
        logD("persistRecentLive insert profile=${row.profileId} programId=$providerId row=${row.describe()}")
        tvProviderProgramDao.upsert(
            row.copy(
                providerProgramId = providerId,
                groupId = stableKey,
                lastPublishedAt = System.currentTimeMillis(),
                lastEngagementAt = System.currentTimeMillis(),
            ),
        )
    }

    private suspend fun buildRecentLiveChannel(profileId: Long): PreviewChannel {
        val renderContext = renderContext()
        // glcn: with several profiles each has its own row, all named the same before ("Recent live" three times on
        // the TV's home): the profile's name tells them apart.
        val profiles = runCatching { profileDao()?.getAllOnce().orEmpty() }.getOrDefault(emptyList())
        val profileName = profiles.takeIf { it.size > 1 }?.firstOrNull { it.id == profileId }?.name?.takeIf { it.isNotBlank() }
        val title = if (profileName != null) renderContext.getString(R.string.launcher_recent_live_title_for, profileName)
        else renderContext.getString(R.string.launcher_recent_live_title)
        return PreviewChannel.Builder()
            .setDisplayName(title)
            .setDescription(renderContext.getString(R.string.launcher_recent_live_description))
            .setAppLinkIntentUri(LauncherDeepLink.OpenLiveSection.toUri())
            .setInternalProviderId(platformInternalId(TvProviderSurface.RECENT_LIVE, profileId, MediaType.LIVE, RECENT_LIVE_CHANNEL_STABLE_KEY))
            // The live icon's banner, so the channel matches the app row after an icon switch.
            .setLogo(resourceUri(AppIconSwitcher.applied(context).banner))
            .build()
    }

    private fun profileDao(): tv.own.owntv.core.database.dao.ProfileDao? =
        org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<tv.own.owntv.core.database.dao.ProfileDao>()

    /**
     * glcn: the TV's home kept rows nobody owned any more — a profile's row published twice (its record lost on a
     * reinstall) or the row of a deleted profile — all named the same. Every "recent live" row of this app that is not
     * the one in use for an existing profile is taken off.
     */
    private suspend fun pruneRecentLiveChannels() {
        val profiles = runCatching { profileDao()?.getAllOnce().orEmpty() }.getOrDefault(emptyList())
        if (profiles.isEmpty()) return
        val kept = profiles.mapNotNull { p ->
            tvProviderProgramDao.find(p.id, TvProviderSurface.RECENT_LIVE, MediaType.LIVE, RECENT_LIVE_CHANNEL_GROUP_ID)?.providerProgramId
        }.toSet()
        val prefix = "owntv:${TvProviderSurface.RECENT_LIVE.name.lowercase()}:"
        val own = runCatching { channelHelper.getAllChannels().filter { it.packageName == context.packageName } }.getOrDefault(emptyList())
        for (ch in own) {
            val internal = ch.internalProviderId ?: continue
            if (internal.startsWith(prefix) && ch.id !in kept) {
                logD("pruneRecentLive delete channelId=${ch.id}")
                runCatching { channelHelper.deletePreviewChannel(ch.id) }
            }
        }
    }

    /** The launcher is a named final renderer; resolve OwnTV-authored copy at publish time. */
    private fun renderContext(): Context = AppLocale.wrap(context, localeStore.currentTag.value)

    private fun safeMillisToInt(value: Long): Int = value.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    private fun safeLiveArtUri(raw: String?): Uri? {
        val value = raw?.trim().orEmpty()
        return when {
            value.startsWith("http://") || value.startsWith("https://") -> value.toUri()
            else -> null
        }
    }

    private fun safeMediaArtUri(raw: String?): Uri? = safeLiveArtUri(raw)

    private fun resourceUri(resId: Int): Uri =
        "android.resource://${context.packageName}/$resId".toUri()

    private fun isHidden(customizations: SectionCustomizations, channel: tv.own.owntv.core.database.entity.ChannelEntity): Boolean =
        CustomizeKeys.channel(channel) in customizations.hiddenItems

    private fun channelDaoName(channel: tv.own.owntv.core.database.entity.ChannelEntity): String = channel.name
    private fun platformInternalId(surface: TvProviderSurface, profileId: Long, mediaType: MediaType, stableKey: String): String =
        "owntv:${surface.name.lowercase()}:${sha256Hex("$profileId|${mediaType.name}|$stableKey")}"

    private fun sha256Hex(value: String): String =
        sha256Bytes(value).joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun sha256Bytes(value: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))

    private fun shouldPublish(
        existing: TvProviderProgramEntity?,
        targetItemId: Long,
        positionMs: Long,
        durationMs: Long,
    ): Boolean {
        val now = System.currentTimeMillis()
        if (existing == null || existing.providerProgramId == null) return true
        if (existing.targetItemId != targetItemId) return true
        if (launcherPlanner.isCompleted(positionMs, durationMs)) return true
        return now - existing.lastPublishedAt >= WATCH_NEXT_PUBLISH_INTERVAL_MS
    }

    private fun persistableRow(
        existing: TvProviderProgramEntity?,
        profileId: Long,
        mediaType: MediaType,
        groupId: Long,
        targetItemId: Long,
        positionMs: Long,
        durationMs: Long,
    ): TvProviderProgramEntity = (existing ?: TvProviderProgramEntity(
        profileId = profileId,
        surface = TvProviderSurface.WATCH_NEXT,
        mediaType = mediaType,
        groupId = groupId,
        targetItemId = targetItemId,
    )).copy(
        profileId = profileId,
        surface = TvProviderSurface.WATCH_NEXT,
        mediaType = mediaType,
        groupId = groupId,
        targetItemId = targetItemId,
        lastPositionMs = positionMs,
        durationMs = durationMs,
        lastEngagementAt = System.currentTimeMillis(),
        lastPublishedAt = System.currentTimeMillis(),
    )

    private fun TvProviderProgramEntity.key(): String = "${surface.name}:${mediaType.name}:$groupId"
}
