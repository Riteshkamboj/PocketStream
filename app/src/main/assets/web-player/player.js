(() => {
    "use strict";

    const DEVICE_ID_KEY = "pocketstream_device_id";
    const TOKEN_KEY = "pocketstream_auth_token";

    function getOrCreateDeviceId() {
        let id = localStorage.getItem(DEVICE_ID_KEY);
        if (!id) {
            id = "web-" + Math.random().toString(36).slice(2, 10) + "-" + Date.now().toString(36);
            localStorage.setItem(DEVICE_ID_KEY, id);
        }
        return id;
    }

    function detectDeviceInfo() {
        const ua = navigator.userAgent || "";
        let type = "PC";
        if (/Android/i.test(ua)) type = /Mobile/i.test(ua) ? "Android" : "Tablet";
        else if (/iPad|Tablet/i.test(ua)) type = "Tablet";
        else if (/iPhone/i.test(ua)) type = "Phone";
        const platform = (navigator.platform || "Browser").split(" ")[0];
        return { name: `${type} (${platform})`, type };
    }

    const state = {
        deviceId: getOrCreateDeviceId(),
        deviceInfo: detectDeviceInfo(),
        token: sessionStorage.getItem(TOKEN_KEY) || "",
        requirePin: false,
        library: null,
        activeTab: "home",
        searchQuery: "",
        ws: null,
        clockOffsetMs: 0,
        currentMedia: null,
        outputMode: "VIDEO_AUDIO",
        audioTarget: "DEVICE",
        subtitleIndex: -1,
        audioAnchorSec: 0,
        syncTimer: null,
        progressTimer: null,
        seekingUI: false
    };

    const $ = (id) => document.getElementById(id);
    const videoEl = $("videoEl");
    const audioEl = $("audioEl");

    // --- Networking Helpers ---

    function authHeaders() {
        const h = { "Content-Type": "application/json" };
        if (state.token) h["Authorization"] = `Bearer ${state.token}`;
        return h;
    }

    function withToken(url) {
        if (!state.token) return url;
        const sep = url.includes("?") ? "&" : "?";
        return `${url}${sep}token=${encodeURIComponent(state.token)}`;
    }

    async function apiGet(path) {
        const resp = await fetch(path, { headers: authHeaders() });
        if (resp.status === 401) {
            showPinModal();
            throw new Error("Unauthorized");
        }
        if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
        return resp.json();
    }

    async function apiPost(path, body) {
        const resp = await fetch(path, {
            method: "POST",
            headers: authHeaders(),
            body: JSON.stringify(body)
        });
        if (resp.status === 401) {
            showPinModal();
            throw new Error("Unauthorized");
        }
        return resp;
    }

    // --- Init & Auth ---

    async function init() {
        bindEvents();
        try {
            const info = await fetch("/api/info").then(r => r.json());
            state.requirePin = !!info.requirePin;
            if (state.requirePin && !state.token) {
                showPinModal();
            } else {
                await startSession();
            }
        } catch (err) {
            setWsStatus(false, "Server unreachable");
        }
    }

    function showPinModal() {
        $("authModal").classList.remove("hidden");
        $("pinInput").focus();
    }

    async function submitPin() {
        const pin = $("pinInput").value.trim();
        $("authError").classList.add("hidden");
        try {
            const resp = await fetch("/api/auth", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ pin })
            });
            if (!resp.ok) {
                $("authError").textContent = "Invalid PIN. Check the PocketStream app on your phone.";
                $("authError").classList.remove("hidden");
                return;
            }
            const data = await resp.json();
            state.token = data.token;
            sessionStorage.setItem(TOKEN_KEY, state.token);
            $("authModal").classList.add("hidden");
            await startSession();
        } catch {
            $("authError").textContent = "Connection error.";
            $("authError").classList.remove("hidden");
        }
    }

    async function startSession() {
        await loadLibrary();
        connectWebSocket();
    }

    async function loadLibrary() {
        state.library = await apiGet(`/api/library?deviceId=${encodeURIComponent(state.deviceId)}`);
        renderLibrary();
    }

    // --- WebSocket & Clock Sync ---

    function connectWebSocket() {
        if (state.ws && state.ws.readyState === WebSocket.OPEN) return;
        const proto = location.protocol === "https:" ? "wss" : "ws";
        const wsUrl = `${proto}://${location.host}/ws?token=${encodeURIComponent(state.token)}`;
        const ws = new WebSocket(wsUrl);
        state.ws = ws;

        ws.onopen = () => {
            setWsStatus(true, "Connected");
            sendWs({
                type: "REGISTER",
                sessionId: state.deviceId,
                deviceName: state.deviceInfo.name,
                deviceType: state.deviceInfo.type,
                outputMode: state.outputMode,
                audioOutputTarget: state.audioTarget
            });
            sendWs({ type: "SYNC_PING", clientTs: Date.now() });
        };

        ws.onmessage = (ev) => {
            let msg;
            try { msg = JSON.parse(ev.data); } catch { return; }
            if (msg.type === "SYNC_PONG") {
                const now = Date.now();
                const rtt = now - (msg.clientTs || now);
                state.clockOffsetMs = (msg.serverTs || now) - (now - rtt / 2);
            } else if (msg.type === "COMMAND" && msg.payload) {
                handleRemoteCommand(msg.payload);
            }
        };

        ws.onclose = () => {
            setWsStatus(false, "Reconnecting...");
            setTimeout(() => {
                if (!state.requirePin || state.token) connectWebSocket();
            }, 2500);
        };
    }

    function sendWs(obj) {
        if (state.ws && state.ws.readyState === WebSocket.OPEN) {
            state.ws.send(JSON.stringify(obj));
        }
    }

    function setWsStatus(online, text) {
        const pill = $("wsStatus");
        pill.classList.toggle("online", online);
        pill.classList.toggle("offline", !online);
        $("wsStatusText").textContent = text;
    }

    function emitSyncState(type = "SYNC_TICK") {
        if (!state.currentMedia) return;
        const posMs = Math.round(getCurrentPlaybackSec() * 1000);
        const durMs = state.currentMedia.durationMs || Math.round((getActiveMediaElement()?.duration || 0) * 1000);
        sendWs({
            type,
            sessionId: state.deviceId,
            deviceName: state.deviceInfo.name,
            deviceType: state.deviceInfo.type,
            mediaId: state.currentMedia.id,
            positionMs: posMs,
            durationMs: durMs,
            speed: getActiveMediaElement()?.playbackRate || 1.0,
            isPlaying: isMediaPlaying(),
            volume: parseFloat($("volumeSlider").value),
            outputMode: state.outputMode,
            audioOutputTarget: state.audioTarget,
            subtitleIndex: state.subtitleIndex,
            isFullscreen: !!document.fullscreenElement,
            clientTimestampMs: Date.now()
        });
    }

    // --- Library Rendering ---

    function renderLibrary() {
        const lib = state.library;
        if (!lib) return;

        const q = state.searchQuery.trim().toLowerCase();
        const matches = (item) => {
            if (!q) return true;
            return (item.title || "").toLowerCase().includes(q) ||
                (item.seriesName || "").toLowerCase().includes(q) ||
                (item.genre || "").toLowerCase().includes(q);
        };

        const hero = $("heroSection");
        const container = $("libraryRows");
        container.innerHTML = "";

        const featured = lib.continueWatching?.[0] || lib.recentlyAdded?.[0] || lib.movies?.[0];
        if (state.activeTab === "home" && !q && featured) {
            hero.classList.remove("hidden");
            hero.innerHTML = `
                <img class="hero-bg" src="${withToken(`/api/thumb/${featured.id}`)}" alt="" />
                <div class="hero-scrim"></div>
                <div class="hero-body">
                    <div class="hero-kicker">Featured Offline Media</div>
                    <h1>${escapeHtml(featured.title)}</h1>
                    <div class="hero-meta">${formatMetaLine(featured)}</div>
                    <button class="btn-primary" id="heroPlayBtn">▶ Play Now</button>
                </div>
            `;
            $("heroPlayBtn").onclick = () => openMedia(featured.id);
        } else {
            hero.classList.add("hidden");
        }

        if (q) {
            const allMovies = (lib.movies || []).filter(matches);
            const allSeries = (lib.series || []).filter(s =>
                s.seriesName.toLowerCase().includes(q) || (s.genre || "").toLowerCase().includes(q)
            );
            const unknown = (lib.unknown || []).filter(matches);
            renderSeriesRow(container, "Matching TV Shows", allSeries);
            renderMediaRow(container, "Matching Movies", allMovies);
            renderMediaRow(container, "Other Videos", unknown);
            if (!container.children.length) {
                container.innerHTML = `<p class="muted">No offline media matched "${escapeHtml(state.searchQuery)}".</p>`;
            }
            return;
        }

        switch (state.activeTab) {
            case "home":
                renderMediaRow(container, "Continue Watching", lib.continueWatching || []);
                renderMediaRow(container, "Recently Added", lib.recentlyAdded || []);
                renderMediaRow(container, "Movies", lib.movies || []);
                renderSeriesRow(container, "TV Shows", lib.series || []);
                renderGenreRows(container, lib.movies || []);
                renderMediaRow(container, "Other Videos", lib.unknown || []);
                break;
            case "movies":
                renderMediaRow(container, "All Movies", lib.movies || []);
                break;
            case "series":
                renderSeriesRow(container, "All TV Shows", lib.series || []);
                break;
            case "continue":
                renderMediaRow(container, "Continue Watching", lib.continueWatching || []);
                break;
            case "recent":
                renderMediaRow(container, "Recently Added", lib.recentlyAdded || []);
                break;
            case "favorites":
                renderMediaRow(container, "Favorites", lib.favorites || []);
                break;
        }

        if (!container.children.length) {
            container.innerHTML = `<p class="muted">No media found in this section yet. Add folders and scan on the PocketStream Android app.</p>`;
        }
    }

    function renderGenreRows(container, movies) {
        const byGenre = {};
        for (const m of movies) {
            if (!m.genre) continue;
            (byGenre[m.genre] = byGenre[m.genre] || []).push(m);
        }
        for (const [genre, items] of Object.entries(byGenre)) {
            renderMediaRow(container, genre, items);
        }
    }

    function renderMediaRow(container, title, items) {
        if (!items || !items.length) return;
        const block = document.createElement("section");
        block.className = "row-block";
        block.innerHTML = `<h2 class="row-title">${escapeHtml(title)} <span class="muted">(${items.length})</span></h2>`;
        const grid = document.createElement("div");
        grid.className = "card-grid";

        for (const item of items) {
            const card = document.createElement("div");
            card.className = "media-card";
            const prog = item.progressPercent || 0;
            card.innerHTML = `
                <div class="thumb-wrap">
                    <img loading="lazy" src="${withToken(`/api/thumb/${item.id}`)}" alt="${escapeHtml(item.title)}" />
                    ${item.resolutionLabel ? `<span class="badge-res">${escapeHtml(item.resolutionLabel)}</span>` : ""}
                    ${prog > 0 ? `<div class="progress-bar"><div class="progress-fill" style="width:${prog}%"></div></div>` : ""}
                </div>
                <div class="card-body">
                    <div class="card-title">${escapeHtml(item.title)}</div>
                    <div class="card-sub">${formatMetaLine(item)}</div>
                </div>
            `;
            card.onclick = () => openMedia(item.id);
            grid.appendChild(card);
        }
        block.appendChild(grid);
        container.appendChild(block);
    }

    function renderSeriesRow(container, title, seriesList) {
        if (!seriesList || !seriesList.length) return;
        const block = document.createElement("section");
        block.className = "row-block";
        block.innerHTML = `<h2 class="row-title">${escapeHtml(title)} <span class="muted">(${seriesList.length})</span></h2>`;
        const grid = document.createElement("div");
        grid.className = "card-grid";

        for (const s of seriesList) {
            const card = document.createElement("div");
            card.className = "media-card";
            card.innerHTML = `
                <div class="thumb-wrap">
                    <img loading="lazy" src="${withToken(`/api/thumb/${s.representativeMediaId}`)}" alt="${escapeHtml(s.seriesName)}" />
                    <span class="badge-res">${s.seasons.length} Season${s.seasons.length > 1 ? "s" : ""}</span>
                </div>
                <div class="card-body">
                    <div class="card-title">${escapeHtml(s.seriesName)}</div>
                    <div class="card-sub">${s.totalEpisodes} Episodes${s.genre ? " • " + escapeHtml(s.genre) : ""}</div>
                </div>
            `;
            card.onclick = () => openSeriesModal(s);
            grid.appendChild(card);
        }
        block.appendChild(grid);
        container.appendChild(block);
    }

    function openSeriesModal(series) {
        $("seriesModalTitle").textContent = series.seriesName;
        $("seriesModalMeta").textContent = `${series.seasons.length} Seasons • ${series.totalEpisodes} Episodes`;
        const tabs = $("seasonTabs");
        const list = $("episodeList");
        tabs.innerHTML = "";

        const showSeason = (season) => {
            Array.from(tabs.children).forEach(b => b.classList.toggle("active", b.dataset.season == season.seasonNumber));
            list.innerHTML = "";
            for (const ep of season.episodes) {
                const row = document.createElement("div");
                row.className = "episode-row";
                row.innerHTML = `
                    <img class="episode-thumb" loading="lazy" src="${withToken(`/api/thumb/${ep.id}`)}" alt="" />
                    <div>
                        <div class="card-title">E${String(ep.episodeNumber || 0).padStart(2, "0")} — ${escapeHtml(ep.episodeTitle || ep.title)}</div>
                        <div class="card-sub">${formatMetaLine(ep)}</div>
                    </div>
                `;
                row.onclick = () => {
                    $("seriesModal").classList.add("hidden");
                    openMedia(ep.id);
                };
                list.appendChild(row);
            }
        };

        series.seasons.forEach((season, idx) => {
            const btn = document.createElement("button");
            btn.className = "season-tab" + (idx === 0 ? " active" : "");
            btn.dataset.season = season.seasonNumber;
            btn.textContent = `Season ${season.seasonNumber}`;
            btn.onclick = () => showSeason(season);
            tabs.appendChild(btn);
        });
        if (series.seasons.length) showSeason(series.seasons[0]);
        $("seriesModal").classList.remove("hidden");
    }

    // --- Independent Media Playback Pipeline ---

    async function openMedia(mediaId) {
        const detail = await apiGet(`/api/media/${mediaId}?deviceId=${encodeURIComponent(state.deviceId)}`);
        state.currentMedia = detail;
        state.audioAnchorSec = 0;

        $("playerTitle").textContent = detail.title;
        $("playerSubtitleMeta").textContent = formatMetaLine(detail);
        $("audioBannerTitle").textContent = detail.title;
        updateFavButton(detail.isFavorite);

        $("prevBtn").classList.toggle("hidden", !detail.prevMediaId);
        $("nextBtn").classList.toggle("hidden", !detail.nextMediaId);

        // Populate subtitles
        const subSel = $("subtitleSelect");
        subSel.innerHTML = `<option value="-1">Off</option>`;
        (detail.subtitles || []).forEach((s) => {
            const opt = document.createElement("option");
            opt.value = String(s.index);
            opt.textContent = s.displayName;
            subSel.appendChild(opt);
        });
        state.subtitleIndex = -1;
        subSel.value = "-1";

        $("playerOverlay").classList.remove("hidden");
        $("playerErrorBanner").classList.add("hidden");

        const resumeSec = detail.resumePositionMs > 5000 ? detail.resumePositionMs / 1000 : 0;
        await applyOutputPipeline(resumeSec, true);
        startPlayerTimers();
    }

    async function applyOutputPipeline(startSec = getCurrentPlaybackSec(), autoPlay = true) {
        if (!state.currentMedia) return;
        const id = state.currentMedia.id;
        const mode = state.outputMode;
        const target = state.audioTarget;

        // Clear error
        $("playerErrorBanner").classList.add("hidden");

        if (mode === "DISABLED") {
            unloadVideo();
            unloadAudio();
            videoEl.classList.add("hidden");
            $("audioOnlyBanner").classList.add("hidden");
            $("disabledBanner").classList.remove("hidden");
            updatePlayButton(false);
            emitSyncState("STATE_UPDATE");
            return;
        }

        $("disabledBanner").classList.add("hidden");

        if (mode === "AUDIO_ONLY") {
            // Stop video decoding completely; use dedicated <audio> stream
            unloadVideo();
            videoEl.classList.add("hidden");
            $("audioOnlyBanner").classList.remove("hidden");
            $("audioBannerSub").textContent = target === "ANDROID_HOST"
                ? "Audio routed to Android Phone (browser muted)."
                : "Audio-only stream active (zero video bandwidth).";

            state.audioAnchorSec = Math.max(0, startSec);
            audioEl.src = withToken(`/api/stream-audio/${id}?start=${state.audioAnchorSec.toFixed(2)}`);
            audioEl.muted = (target !== "DEVICE");
            audioEl.volume = parseFloat($("volumeSlider").value);
            if (autoPlay) {
                audioEl.play().catch(() => {});
            }
            updatePlayButton(autoPlay);
            emitSyncState("STATE_UPDATE");
            return;
        }

        // VIDEO_AUDIO or VIDEO_ONLY
        unloadAudio();
        $("audioOnlyBanner").classList.add("hidden");
        videoEl.classList.remove("hidden");

        const desiredSrc = withToken(`/api/stream/${id}`);
        if (!videoEl.getAttribute("src") || !videoEl.src.includes(`/api/stream/${id}`)) {
            videoEl.src = desiredSrc;
            attachSubtitleTracks();
            videoEl.onloadedmetadata = () => {
                if (startSec > 0 && startSec < (videoEl.duration || Infinity)) {
                    videoEl.currentTime = startSec;
                }
                if (autoPlay) videoEl.play().catch(() => {});
            };
        } else {
            if (Math.abs((videoEl.currentTime || 0) - startSec) > 0.75 && startSec >= 0) {
                videoEl.currentTime = startSec;
            }
            if (autoPlay && videoEl.paused) {
                videoEl.play().catch(() => {});
            }
        }

        // Mute browser video if VIDEO_ONLY or audio routed to Android Phone
        const muteLocalVideo = (mode === "VIDEO_ONLY") || (target !== "DEVICE");
        videoEl.muted = muteLocalVideo;
        videoEl.volume = parseFloat($("volumeSlider").value);
        updatePlayButton(!videoEl.paused || autoPlay);
        emitSyncState("STATE_UPDATE");
    }

    function attachSubtitleTracks() {
        Array.from(videoEl.querySelectorAll("track")).forEach(t => t.remove());
        if (!state.currentMedia || !state.currentMedia.subtitles) return;
        for (const s of state.currentMedia.subtitles) {
            const tr = document.createElement("track");
            tr.kind = "subtitles";
            tr.label = s.displayName;
            tr.srclang = (s.language || "en").slice(0, 2).toLowerCase();
            tr.src = withToken(`/api/subtitles/${state.currentMedia.id}?track=${s.index}`);
            videoEl.appendChild(tr);
        }
        applySubtitleSelection();
    }

    function applySubtitleSelection() {
        const tracks = videoEl.textTracks;
        for (let i = 0; i < tracks.length; i++) {
            tracks[i].mode = (i === state.subtitleIndex) ? "showing" : "disabled";
        }
    }

    function unloadVideo() {
        videoEl.pause();
        videoEl.removeAttribute("src");
        videoEl.load();
    }

    function unloadAudio() {
        audioEl.pause();
        audioEl.removeAttribute("src");
        audioEl.load();
    }

    function getActiveMediaElement() {
        if (state.outputMode === "AUDIO_ONLY") return audioEl;
        if (state.outputMode === "DISABLED") return null;
        return videoEl;
    }

    function getCurrentPlaybackSec() {
        if (state.outputMode === "AUDIO_ONLY") {
            return state.audioAnchorSec + (audioEl.currentTime || 0);
        }
        return videoEl.currentTime || 0;
    }

    function getTotalDurationSec() {
        if (state.currentMedia?.durationMs > 0) return state.currentMedia.durationMs / 1000;
        const el = getActiveMediaElement();
        return (el && isFinite(el.duration)) ? el.duration : 0;
    }

    function isMediaPlaying() {
        const el = getActiveMediaElement();
        return !!(el && !el.paused && !el.ended);
    }

    function togglePlayPause() {
        if (state.outputMode === "DISABLED") return;
        const el = getActiveMediaElement();
        if (!el) return;
        if (el.paused) {
            el.play().catch(() => {});
            updatePlayButton(true);
        } else {
            el.pause();
            updatePlayButton(false);
        }
        emitSyncState("STATE_UPDATE");
    }

    function seekToSeconds(sec) {
        const dur = getTotalDurationSec();
        const clamped = Math.max(0, dur > 0 ? Math.min(sec, dur) : sec);
        if (state.outputMode === "AUDIO_ONLY") {
            const wasPlaying = !audioEl.paused;
            applyOutputPipeline(clamped, wasPlaying);
        } else if (state.outputMode !== "DISABLED") {
            videoEl.currentTime = clamped;
            emitSyncState("STATE_UPDATE");
        }
    }

    function closePlayer() {
        saveProgressNow();
        stopPlayerTimers();
        unloadVideo();
        unloadAudio();
        if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
        $("playerOverlay").classList.add("hidden");
        sendWs({
            type: "STATE_UPDATE",
            sessionId: state.deviceId,
            deviceName: state.deviceInfo.name,
            deviceType: state.deviceInfo.type,
            clearMedia: true,
            isPlaying: false,
            outputMode: state.outputMode,
            audioOutputTarget: state.audioTarget
        });
        state.currentMedia = null;
        loadLibrary().catch(() => {});
    }

    function handleRemoteCommand(cmd) {
        const action = cmd.action;
        switch (action) {
            case "PLAY": {
                const el = getActiveMediaElement();
                if (el) {
                    el.play().then(() => {
                        updatePlayButton(true);
                        emitSyncState("STATE_UPDATE");
                    }).catch(() => {
                        // Browser autoplay may require muted playback first
                        el.muted = true;
                        el.play().then(() => {
                            updatePlayButton(true);
                            emitSyncState("STATE_UPDATE");
                        }).catch(() => {});
                    });
                }
                break;
            }
            case "PAUSE": {
                const el = getActiveMediaElement();
                if (el) el.pause();
                updatePlayButton(false);
                emitSyncState("STATE_UPDATE");
                break;
            }
            case "STOP":
                closePlayer();
                break;
            case "SEEK":
                seekToSeconds((cmd.positionMs || 0) / 1000);
                break;
            case "SEEK_DELTA":
                seekToSeconds(getCurrentPlaybackSec() + (cmd.deltaMs || 0) / 1000);
                break;
            case "SET_VOLUME": {
                const v = Math.max(0, Math.min(1, Number(cmd.volume ?? 1)));
                $("volumeSlider").value = String(v);
                videoEl.volume = v;
                audioEl.volume = v;
                emitSyncState("STATE_UPDATE");
                break;
            }
            case "SET_OUTPUT_MODE":
                if (cmd.outputMode) {
                    state.outputMode = cmd.outputMode;
                    $("outputModeSelect").value = cmd.outputMode;
                    applyOutputPipeline(getCurrentPlaybackSec(), isMediaPlaying());
                }
                break;
            case "SET_AUDIO_TARGET":
                if (cmd.audioOutputTarget) {
                    state.audioTarget = cmd.audioOutputTarget;
                    $("audioTargetSelect").value = cmd.audioOutputTarget;
                    if (cmd.audioOutputTarget === "ANDROID_HOST" && state.outputMode === "VIDEO_AUDIO") {
                        state.outputMode = "VIDEO_ONLY";
                        $("outputModeSelect").value = "VIDEO_ONLY";
                    } else if (cmd.audioOutputTarget === "DEVICE" && state.outputMode === "VIDEO_ONLY") {
                        state.outputMode = "VIDEO_AUDIO";
                        $("outputModeSelect").value = "VIDEO_AUDIO";
                    }
                    applyOutputPipeline(getCurrentPlaybackSec(), isMediaPlaying());
                }
                break;
            case "SET_SUBTITLE":
                state.subtitleIndex = Number(cmd.subtitleIndex ?? -1);
                $("subtitleSelect").value = String(state.subtitleIndex);
                applySubtitleSelection();
                emitSyncState("STATE_UPDATE");
                break;
            case "TOGGLE_FULLSCREEN":
                toggleFullscreen();
                break;
            case "NEXT":
                if (state.currentMedia?.nextMediaId) openMedia(state.currentMedia.nextMediaId);
                break;
            case "PREV":
                if (state.currentMedia?.prevMediaId) openMedia(state.currentMedia.prevMediaId);
                break;
            case "PLAY_MEDIA":
                if (cmd.mediaId) openMedia(cmd.mediaId);
                break;
        }
    }

    function toggleFullscreen() {
        const el = $("playerOverlay");
        if (!document.fullscreenElement) {
            el.requestFullscreen?.().catch(() => {});
        } else {
            document.exitFullscreen?.().catch(() => {});
        }
    }

    function startPlayerTimers() {
        stopPlayerTimers();
        state.syncTimer = setInterval(() => {
            updateTimelineUI();
            if (state.currentMedia && isMediaPlaying()) {
                emitSyncState("SYNC_TICK");
            }
        }, 1000);
        state.progressTimer = setInterval(() => {
            saveProgressNow();
        }, 5000);
    }

    function stopPlayerTimers() {
        clearInterval(state.syncTimer);
        clearInterval(state.progressTimer);
    }

    function saveProgressNow() {
        if (!state.currentMedia) return;
        const posMs = Math.round(getCurrentPlaybackSec() * 1000);
        const durMs = Math.round(getTotalDurationSec() * 1000);
        if (posMs <= 0) return;
        apiPost("/api/progress", {
            mediaId: state.currentMedia.id,
            deviceId: state.deviceId,
            positionMs: posMs,
            durationMs: durMs
        }).catch(() => {});
    }

    function updateTimelineUI() {
        const cur = getCurrentPlaybackSec();
        const dur = getTotalDurationSec();
        $("timeCurrent").textContent = formatTime(cur);
        $("timeDuration").textContent = formatTime(dur);
        if (!state.seekingUI && dur > 0) {
            $("seekSlider").value = String(Math.round((cur / dur) * 1000));
        }
    }

    function updatePlayButton(playing) {
        $("playPauseBtn").textContent = playing ? "⏸ Pause" : "▶ Play";
    }

    function updateFavButton(isFav) {
        $("favToggleBtn").textContent = isFav ? "★ Favorited" : "☆ Favorite";
    }

    // --- Event Bindings ---

    function bindEvents() {
        $("authSubmitBtn").onclick = submitPin;
        $("pinInput").onkeydown = (e) => { if (e.key === "Enter") submitPin(); };

        $("navLinks").onclick = (e) => {
            const btn = e.target.closest(".nav-btn");
            if (!btn) return;
            state.activeTab = btn.dataset.tab;
            Array.from($("navLinks").children).forEach(b => b.classList.toggle("active", b === btn));
            renderLibrary();
        };

        $("searchInput").oninput = (e) => {
            state.searchQuery = e.target.value;
            renderLibrary();
        };

        $("closeSeriesBtn").onclick = () => $("seriesModal").classList.add("hidden");
        $("closePlayerBtn").onclick = closePlayer;
        $("fullscreenBtn").onclick = toggleFullscreen;
        $("playPauseBtn").onclick = togglePlayPause;
        $("rewBtn").onclick = () => seekToSeconds(getCurrentPlaybackSec() - 10);
        $("fwdBtn").onclick = () => seekToSeconds(getCurrentPlaybackSec() + 10);
        $("prevBtn").onclick = () => { if (state.currentMedia?.prevMediaId) openMedia(state.currentMedia.prevMediaId); };
        $("nextBtn").onclick = () => { if (state.currentMedia?.nextMediaId) openMedia(state.currentMedia.nextMediaId); };

        $("favToggleBtn").onclick = async () => {
            if (!state.currentMedia) return;
            const nextVal = !state.currentMedia.isFavorite;
            state.currentMedia.isFavorite = nextVal;
            updateFavButton(nextVal);
            await apiPost("/api/favorite", { mediaId: state.currentMedia.id, favorite: nextVal });
        };

        $("seekSlider").oninput = () => { state.seekingUI = true; };
        $("seekSlider").onchange = () => {
            state.seekingUI = false;
            const dur = getTotalDurationSec();
            if (dur > 0) {
                seekToSeconds((Number($("seekSlider").value) / 1000) * dur);
            }
        };

        $("volumeSlider").oninput = () => {
            const v = parseFloat($("volumeSlider").value);
            videoEl.volume = v;
            audioEl.volume = v;
            emitSyncState("STATE_UPDATE");
        };

        $("outputModeSelect").onchange = () => {
            state.outputMode = $("outputModeSelect").value;
            if (state.outputMode === "VIDEO_AUDIO" && state.audioTarget === "ANDROID_HOST") {
                state.audioTarget = "DEVICE";
                $("audioTargetSelect").value = "DEVICE";
            }
            applyOutputPipeline(getCurrentPlaybackSec(), isMediaPlaying() || state.outputMode !== "DISABLED");
        };

        $("audioTargetSelect").onchange = () => {
            state.audioTarget = $("audioTargetSelect").value;
            if (state.audioTarget === "ANDROID_HOST" && state.outputMode === "VIDEO_AUDIO") {
                state.outputMode = "VIDEO_ONLY";
                $("outputModeSelect").value = "VIDEO_ONLY";
            } else if (state.audioTarget === "DEVICE" && state.outputMode === "VIDEO_ONLY") {
                state.outputMode = "VIDEO_AUDIO";
                $("outputModeSelect").value = "VIDEO_AUDIO";
            }
            applyOutputPipeline(getCurrentPlaybackSec(), isMediaPlaying());
        };

        $("subtitleSelect").onchange = () => {
            state.subtitleIndex = Number($("subtitleSelect").value);
            applySubtitleSelection();
            emitSyncState("STATE_UPDATE");
        };

        videoEl.onplay = () => { updatePlayButton(true); emitSyncState("STATE_UPDATE"); };
        videoEl.onpause = () => { updatePlayButton(false); emitSyncState("STATE_UPDATE"); };
        videoEl.onerror = () => {
            $("playerErrorBanner").textContent = "Playback error: this browser may not support the video codec.";
            $("playerErrorBanner").classList.remove("hidden");
        };

        audioEl.onplay = () => { updatePlayButton(true); emitSyncState("STATE_UPDATE"); };
        audioEl.onpause = () => { updatePlayButton(false); emitSyncState("STATE_UPDATE"); };

        document.addEventListener("keydown", (e) => {
            if ($("playerOverlay").classList.contains("hidden")) return;
            if (e.code === "Space") { e.preventDefault(); togglePlayPause(); }
            else if (e.code === "ArrowLeft") seekToSeconds(getCurrentPlaybackSec() - 10);
            else if (e.code === "ArrowRight") seekToSeconds(getCurrentPlaybackSec() + 10);
            else if (e.key === "f" || e.key === "F") toggleFullscreen();
        });
    }

    // --- Formatters ---

    function formatMetaLine(item) {
        const parts = [];
        if (item.releaseYear) parts.push(item.releaseYear);
        if (item.durationLabel) parts.push(item.durationLabel);
        if (item.resolutionLabel) parts.push(item.resolutionLabel);
        if (item.genre) parts.push(item.genre);
        return parts.join(" • ") || "Local Video";
    }

    function formatTime(sec) {
        if (!isFinite(sec) || sec < 0) return "0:00";
        const s = Math.floor(sec);
        const h = Math.floor(s / 3600);
        const m = Math.floor((s % 3600) / 60);
        const r = s % 60;
        return h > 0
            ? `${h}:${String(m).padStart(2, "0")}:${String(r).padStart(2, "0")}`
            : `${m}:${String(r).padStart(2, "0")}`;
    }

    function escapeHtml(str) {
        return String(str || "").replace(/[&<>"']/g, (c) => ({
            "&": "&amp;", "<": "&lt;", ">": "&gt;", "\"": "&quot;", "'": "&#39;"
        }[c]));
    }

    init();
})();
