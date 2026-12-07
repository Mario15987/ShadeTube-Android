package app.shadetube.android.spotify

import app.shadetube.android.core.SecureStore
import app.shadetube.android.db.AccountDao
import app.shadetube.android.db.AccountEntity
import app.shadetube.android.model.Playlist
import app.shadetube.android.model.UserProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.SecureRandom

sealed interface SessionState {
    data object SignedOut : SessionState
    data object SigningIn : SessionState
    data class SignedIn(val profile: UserProfile, val accountId: String = "") : SessionState
    data class Error(val message: String) : SessionState
}

class SpotifySession(
    private val auth: SpotifyAuth,
    val api: SpotifyApi,
    private val secureStore: SecureStore,
    private val accountDao: AccountDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tokenMutex = Mutex()
    private val rng = SecureRandom()

    val accounts: StateFlow<List<AccountEntity>> = accountDao.observeAll()
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _activeAccountId = MutableStateFlow(GUEST_ACCOUNT_ID)
    val activeAccountId: StateFlow<String> = _activeAccountId.asStateFlow()

    private val _state = MutableStateFlow<SessionState>(SessionState.SignedOut)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _likedTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val likedTrackIds: StateFlow<Set<String>> = _likedTrackIds.asStateFlow()

    private val _savedAlbumIds = MutableStateFlow<Set<String>>(emptySet())
    val savedAlbumIds: StateFlow<Set<String>> = _savedAlbumIds.asStateFlow()

    private val _followedArtistIds = MutableStateFlow<Set<String>>(emptySet())
    val followedArtistIds: StateFlow<Set<String>> = _followedArtistIds.asStateFlow()

    private val _editablePlaylists = MutableStateFlow<List<Playlist>>(emptyList())
    val editablePlaylists: StateFlow<List<Playlist>> = _editablePlaylists.asStateFlow()

    private val _libraryRevision = MutableStateFlow(0L)
    val libraryRevision: StateFlow<Long> = _libraryRevision.asStateFlow()

    private var currentSpDc: String = ""
    private var currentToken: String = ""
    private var tokenExpiresAtMs: Long = 0L

    val isSignedIn: Boolean get() = _state.value is SessionState.SignedIn

    init {
        api.setTokenRenewer { stale -> refreshToken(stale) }
    }

    fun restoreSessionAsync() {
        scope.launch { restoreSession() }
    }

    suspend fun restoreSession() = withContext(Dispatchers.IO) {
        migrateLegacyCookieIfNeeded()
        val all = accountDao.getAll()
        val savedActiveId = secureStore.getSecret(KEY_ACTIVE_ACCOUNT_ID).orEmpty()
        val candidate = all.firstOrNull { it.id == savedActiveId && it.signedIn }
            ?: all.firstOrNull { it.signedIn }
        if (candidate == null) {
            clearActiveSessionState()
            return@withContext
        }
        val spDc = secureStore.getSecret(cookieKey(candidate.id)).orEmpty()
        if (spDc.isEmpty()) {
            accountDao.upsert(candidate.copy(signedIn = false))
            clearActiveSessionState()
            return@withContext
        }
        signInAccountInternal(candidate.id, spDc, persistCookie = false, cachedAccount = candidate)
    }

    /**
     * Signs in a new or existing Spotify account via sp_dc cookie and switches to it.
     */
    suspend fun signInWithSpDc(raw: String): Result<UserProfile> {
        val parsed = SpotifyAuth.parseSpDc(raw)
        if (parsed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Invalid sp_dc cookie format"))
        }
        return signInAccountInternal(accountId = null, spDc = parsed, persistCookie = true, cachedAccount = null)
    }

    /**
     * Switches instantaneously to another saved Spotify account without re-login.
     */
    suspend fun switchAccount(accountId: String): Result<UserProfile> = withContext(Dispatchers.IO) {
        if (accountId == _activeAccountId.value && isSignedIn) {
            val current = (_state.value as? SessionState.SignedIn)?.profile ?: UserProfile()
            return@withContext Result.success(current)
        }
        val acct = accountDao.getById(accountId)
            ?: return@withContext Result.failure(IllegalArgumentException("Account not found"))
        val spDc = secureStore.getSecret(cookieKey(accountId)).orEmpty()
        if (spDc.isEmpty()) {
            accountDao.upsert(acct.copy(signedIn = false))
            return@withContext Result.failure(AuthException("Session expired, sign in again", refused = true))
        }
        signInAccountInternal(accountId, spDc, persistCookie = false, cachedAccount = acct)
    }

    private suspend fun signInAccountInternal(
        accountId: String?,
        spDc: String,
        persistCookie: Boolean,
        cachedAccount: AccountEntity?,
    ): Result<UserProfile> = withContext(Dispatchers.IO) {
        val previousState = _state.value
        _state.value = SessionState.SigningIn
        try {
            val bundle = auth.fetchAccessToken(spDc)
            tokenMutex.withLock {
                currentSpDc = spDc
                currentToken = bundle.accessToken
                tokenExpiresAtMs = bundle.expiresAtMs
                api.setCredentials(bundle.accessToken, spDc)
            }
            val fetchedProfile = runCatching { api.me() }.getOrDefault(UserProfile())
            val profile = if (fetchedProfile.valid) {
                fetchedProfile
            } else if (cachedAccount != null) {
                UserProfile(
                    id = cachedAccount.userUri,
                    name = cachedAccount.displayName,
                    username = cachedAccount.username,
                    imageUrl = cachedAccount.imageUrl,
                )
            } else {
                fetchedProfile
            }

            // Deduplicate if this Spotify user is already saved under an existing account slot
            val existingByUser = if (profile.id.isNotEmpty()) accountDao.findByUserUri(profile.id) else null
            val resolvedId = accountId ?: existingByUser?.id ?: generateAccountId()
            val nowSec = System.currentTimeMillis() / 1000L
            val existingRow = cachedAccount ?: existingByUser ?: accountDao.getById(resolvedId)
            val entity = AccountEntity(
                id = resolvedId,
                userUri = profile.id.ifEmpty { existingRow?.userUri.orEmpty() },
                username = profile.username.ifEmpty { existingRow?.username.orEmpty() },
                displayName = profile.name.ifEmpty { existingRow?.displayName.orEmpty() },
                imageUrl = profile.imageUrl.ifEmpty { existingRow?.imageUrl.orEmpty() },
                addedAtSec = existingRow?.addedAtSec?.takeIf { it > 0L } ?: nowSec,
                lastUsedAtSec = nowSec,
                signedIn = true,
            )
            accountDao.upsert(entity)
            if (persistCookie) {
                secureStore.putSecret(cookieKey(resolvedId), spDc)
            }
            secureStore.putSecret(KEY_ACTIVE_ACCOUNT_ID, resolvedId)

            _activeAccountId.value = resolvedId
            _likedTrackIds.value = emptySet()
            _savedAlbumIds.value = emptySet()
            _followedArtistIds.value = emptySet()
            _editablePlaylists.value = emptyList()
            _state.value = SessionState.SignedIn(profile, resolvedId)
            bumpLibraryRevision()
            scope.launch { preloadAccountLibraryState() }
            Result.success(profile)
        } catch (e: CancellationException) {
            if (currentToken.isEmpty()) _state.value = previousState
            throw e
        } catch (e: AuthException) {
            if (e.refused) {
                if (accountId != null) {
                    secureStore.removeSecret(cookieKey(accountId))
                    accountDao.getById(accountId)?.let { accountDao.upsert(it.copy(signedIn = false)) }
                }
                if (currentSpDc == spDc || previousState !is SessionState.SignedIn) {
                    clearActiveSessionState()
                } else {
                    _state.value = previousState
                }
            } else {
                _state.value = if (previousState is SessionState.SignedIn && accountId != _activeAccountId.value) {
                    previousState
                } else {
                    SessionState.Error(e.message ?: "Spotify sign-in failed")
                }
            }
            Result.failure(e)
        } catch (e: Exception) {
            _state.value = if (previousState is SessionState.SignedIn && accountId != _activeAccountId.value) {
                previousState
            } else {
                SessionState.Error(e.message ?: "Spotify sign-in failed")
            }
            Result.failure(e)
        }
    }

    fun signOut() {
        val active = _activeAccountId.value
        if (active == GUEST_ACCOUNT_ID) {
            clearActiveSessionState()
            return
        }
        scope.launch { signOutAccount(active) }
    }

    suspend fun signOutAccount(accountId: String, removeAccount: Boolean = false) = withContext(Dispatchers.IO) {
        secureStore.removeSecret(cookieKey(accountId))
        if (removeAccount) {
            accountDao.deleteById(accountId)
        } else {
            accountDao.getById(accountId)?.let { accountDao.upsert(it.copy(signedIn = false)) }
        }
        if (accountId != _activeAccountId.value) return@withContext

        // Hand over to another signed-in account if present
        val next = accountDao.getAll().firstOrNull { it.id != accountId && it.signedIn }
        if (next != null) {
            val res = switchAccount(next.id)
            if (res.isSuccess) return@withContext
        }
        secureStore.removeSecret(KEY_ACTIVE_ACCOUNT_ID)
        clearActiveSessionState()
    }

    private fun clearActiveSessionState() {
        currentSpDc = ""
        currentToken = ""
        tokenExpiresAtMs = 0L
        api.clearCredentials()
        _activeAccountId.value = GUEST_ACCOUNT_ID
        _likedTrackIds.value = emptySet()
        _savedAlbumIds.value = emptySet()
        _followedArtistIds.value = emptySet()
        _editablePlaylists.value = emptyList()
        _state.value = SessionState.SignedOut
        bumpLibraryRevision()
    }

    suspend fun refreshToken(staleToken: String = ""): String = tokenMutex.withLock {
        if (currentSpDc.isEmpty()) return@withLock ""
        val now = System.currentTimeMillis()
        if (currentToken.isNotEmpty() && currentToken != staleToken && tokenExpiresAtMs - now > 60_000L) {
            return@withLock currentToken
        }
        return@withLock try {
            val bundle = auth.fetchAccessToken(currentSpDc)
            currentToken = bundle.accessToken
            tokenExpiresAtMs = bundle.expiresAtMs
            api.setAccessToken(bundle.accessToken)
            bundle.accessToken
        } catch (e: AuthException) {
            if (e.refused) {
                val active = _activeAccountId.value
                if (active != GUEST_ACCOUNT_ID) {
                    secureStore.removeSecret(cookieKey(active))
                    runCatching { accountDao.getById(active)?.let { accountDao.upsert(it.copy(signedIn = false)) } }
                }
                clearActiveSessionState()
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    suspend fun preloadAccountLibraryState() = withContext(Dispatchers.IO) {
        if (!isSignedIn) return@withContext
        val expectedAccount = _activeAccountId.value
        runCatching {
            val ids = mutableSetOf<String>()
            var offset = 0
            for (page in 0 until 10) {
                val (p, _) = api.savedTracks(offset = offset, limit = 50)
                p.items.forEach { ids.add(it.id) }
                if (!p.hasMore) break
                offset = p.nextOffset
            }
            if (_activeAccountId.value == expectedAccount) _likedTrackIds.value = ids
        }
        runCatching {
            val pls = api.libraryPlaylists()
            if (_activeAccountId.value == expectedAccount) {
                _editablePlaylists.value = pls.filter { it.editable && it.id.startsWith("spotify:playlist:") }
            }
        }
        runCatching {
            val albums = api.libraryAlbums()
            if (_activeAccountId.value == expectedAccount) {
                _savedAlbumIds.value = albums.mapTo(HashSet()) { it.id }
            }
        }
        runCatching {
            val artists = api.libraryArtists()
            if (_activeAccountId.value == expectedAccount) {
                _followedArtistIds.value = artists.mapTo(HashSet()) { it.id }
            }
        }
    }

    suspend fun toggleLike(trackId: String): Boolean {
        if (!isSignedIn || !trackId.startsWith("spotify:track:")) return false
        val wasLiked = trackId in _likedTrackIds.value
        val target = !wasLiked
        _likedTrackIds.value = if (target) _likedTrackIds.value + trackId else _likedTrackIds.value - trackId
        val ok = api.setTracksSaved(listOf(trackId), target)
        if (!ok) {
            _likedTrackIds.value = if (wasLiked) _likedTrackIds.value + trackId else _likedTrackIds.value - trackId
        }
        return ok
    }

    suspend fun toggleSaveAlbum(albumId: String): Boolean {
        if (!isSignedIn || !albumId.startsWith("spotify:album:")) return false
        val wasSaved = albumId in _savedAlbumIds.value
        val target = !wasSaved
        _savedAlbumIds.value = if (target) _savedAlbumIds.value + albumId else _savedAlbumIds.value - albumId
        val ok = api.setAlbumsSaved(listOf(albumId), target)
        if (!ok) {
            _savedAlbumIds.value = if (wasSaved) _savedAlbumIds.value + albumId else _savedAlbumIds.value - albumId
        } else {
            bumpLibraryRevision()
        }
        return ok
    }

    suspend fun toggleFollowArtist(artistId: String): Boolean {
        if (!isSignedIn || !artistId.startsWith("spotify:artist:")) return false
        val wasFollowing = artistId in _followedArtistIds.value
        val target = !wasFollowing
        _followedArtistIds.value = if (target) _followedArtistIds.value + artistId else _followedArtistIds.value - artistId
        val ok = api.setArtistsFollowed(listOf(artistId), target)
        if (!ok) {
            _followedArtistIds.value = if (wasFollowing) _followedArtistIds.value + artistId else _followedArtistIds.value - artistId
        } else {
            bumpLibraryRevision()
        }
        return ok
    }

    suspend fun createPlaylist(name: String, description: String = "", initialTrackUris: List<String> = emptyList()): Result<String> =
        withContext(Dispatchers.IO) {
            if (!isSignedIn) return@withContext Result.failure(IllegalStateException("Not signed in to Spotify"))
            runCatching {
                val uri = api.createPlaylist(name, description)
                if (initialTrackUris.isNotEmpty()) {
                    api.addToPlaylist(uri, initialTrackUris)
                }
                val newPl = Playlist(
                    id = uri,
                    name = name.trim(),
                    description = description.trim(),
                    ownerId = api.currentUsername(),
                    totalTracks = initialTrackUris.size,
                    countKnown = true,
                    owned = true,
                    editable = true,
                    addedAtSec = System.currentTimeMillis() / 1000L,
                )
                _editablePlaylists.value = listOf(newPl) + _editablePlaylists.value
                bumpLibraryRevision()
                uri
            }
        }

    suspend fun addTracksToPlaylist(playlistUri: String, trackUris: List<String>): Boolean = withContext(Dispatchers.IO) {
        if (!isSignedIn) return@withContext false
        val ok = api.addToPlaylist(playlistUri, trackUris)
        if (ok) bumpLibraryRevision()
        ok
    }

    suspend fun removeTracksFromPlaylist(playlistUri: String, uids: List<String>): Boolean = withContext(Dispatchers.IO) {
        if (!isSignedIn) return@withContext false
        val ok = api.removeFromPlaylist(playlistUri, uids)
        if (ok) bumpLibraryRevision()
        ok
    }

    suspend fun moveTrackInPlaylist(
        playlistUri: String,
        uid: String,
        moveType: String,
        fromUid: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isSignedIn) return@withContext false
        val ok = api.moveItemsInPlaylist(playlistUri, listOf(uid), moveType, fromUid)
        if (ok) bumpLibraryRevision()
        ok
    }

    suspend fun updatePlaylistDetails(
        uri: String,
        name: String? = null,
        description: String? = null,
        coverJpegBytes: ByteArray? = null,
        removeCover: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isSignedIn) return@withContext false
        val ok = api.updatePlaylistDetails(uri, name, description, coverJpegBytes, removeCover)
        if (ok) {
            if (!name.isNullOrBlank()) {
                _editablePlaylists.value = _editablePlaylists.value.map {
                    if (it.id == uri) it.copy(name = name.trim(), description = description ?: it.description) else it
                }
            }
            bumpLibraryRevision()
        }
        ok
    }

    suspend fun deletePlaylist(uri: String): Boolean = withContext(Dispatchers.IO) {
        if (!isSignedIn) return@withContext false
        val ok = api.deleteOrUnfollowPlaylist(uri)
        if (ok) {
            _editablePlaylists.value = _editablePlaylists.value.filterNot { it.id == uri }
            bumpLibraryRevision()
        }
        ok
    }

    fun bumpLibraryRevision() {
        _libraryRevision.value = _libraryRevision.value + 1L
    }

    private suspend fun migrateLegacyCookieIfNeeded() {
        val legacy = secureStore.getSecret(LEGACY_KEY_SP_DC).orEmpty()
        if (legacy.isEmpty()) return
        if (accountDao.getAll().isEmpty()) {
            val id = generateAccountId()
            val nowSec = System.currentTimeMillis() / 1000L
            accountDao.upsert(AccountEntity(id = id, addedAtSec = nowSec, lastUsedAtSec = nowSec, signedIn = true))
            secureStore.putSecret(cookieKey(id), legacy)
            secureStore.putSecret(KEY_ACTIVE_ACCOUNT_ID, id)
        }
        secureStore.removeSecret(LEGACY_KEY_SP_DC)
    }

    private fun generateAccountId(): String {
        val bytes = ByteArray(4)
        rng.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun cookieKey(accountId: String): String = "spotify_sp_dc_$accountId"

    companion object {
        const val GUEST_ACCOUNT_ID = "guest"
        private const val LEGACY_KEY_SP_DC = "spotify_sp_dc"
        private const val KEY_ACTIVE_ACCOUNT_ID = "spotify_active_account_id"
    }
}
