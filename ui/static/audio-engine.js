if (!window.YanMoAudioEngine) {
class YanMoAudioEngine {
    constructor() {
        this.playlist = window.USER_PLAYLIST || [];
        this.currentIndex = -1; // -1 means no track selected yet

        // Elements
        this.audioA = new Audio();
        this.audioB = new Audio();

        // Mode: 'list' (List Loop), 'single' (Single Loop), 'shuffle' (Weighted Random)
        this.mode = localStorage.getItem('yanmo_audio_mode') || 'shuffle';

        // State
        this.isPlaying = false;
        // 「想不想放」与「此刻放没放」分开记：切页瞬间浏览器会先 pause，
        // 只看 isPlaying 会把「正在播放」记成「用户暂停」，下一页就再也不续播了。
        this.wantPlaying = false;
        this.activeAudio = 'A'; // Which audio element is currently playing the foreground track
        this.fadeDuration = 2000; // 2 seconds crossfade
        this.birthdayTrack = '/static/audio/happy_birthday.wav';
        this.birthdayPlayed = false;

        this.initRatings();
        this.setupListeners();
        this.setupErrorHandlers();

        // 跨页续播：状态快照存 sessionStorage（同一标签页内跨页面保留）
        this.STATE_KEY = 'yanmo_audio_state';
        this.lastSave = 0;
        this.bindStatePersistence();
        this.restoreState();
    }

    initRatings() {
        // Load ratings from localStorage: { "filename.mp3": "like" | "neutral" | "dislike" }
        try {
            this.ratings = JSON.parse(localStorage.getItem('yanmo_audio_ratings')) || {};
        } catch (e) {
            this.ratings = {};
        }
    }

    getWeight(trackSrc) {
        const rating = this.ratings[trackSrc];
        if (rating === 'like') return 10;
        if (rating === 'dislike') return 0; // Exclude from random if disliked
        return 2; // neutral
    }

    saveRating(trackSrc, rating) {
        this.ratings[trackSrc] = rating;
        localStorage.setItem('yanmo_audio_ratings', JSON.stringify(this.ratings));
        this.updateUI();
    }

    setMode(mode) {
        this.mode = mode;
        localStorage.setItem('yanmo_audio_mode', mode);
        this.updateUI();
        this.emitState();
        this.saveState(true);
    }

    checkBirthday() {
        if (this.birthdayPlayed) return false;
        const bdayStr = localStorage.getItem('yanmo_birthday');
        if (!bdayStr) return false;

        const today = new Date();
        const mm = String(today.getMonth() + 1).padStart(2, '0');
        const dd = String(today.getDate()).padStart(2, '0');
        const todayMMDD = `${mm}-${dd}`;

        // Input format expected: YYYY-MM-DD
        const userMMDD = bdayStr.substring(5);
        if (todayMMDD === userMMDD) {
            this.birthdayPlayed = true;
            return true;
        }
        return false;
    }

    getNextTrackIndex() {
        if (this.checkBirthday()) {
            return 'birthday';
        }

        if (this.mode === 'single' && this.currentIndex !== -1) {
            return this.currentIndex;
        }

        if (this.mode === 'list') {
            return (this.currentIndex + 1) % this.playlist.length;
        }

        if (this.mode === 'shuffle') {
            let totalWeight = 0;
            const weights = this.playlist.map(track => {
                const w = this.getWeight(track.src);
                totalWeight += w;
                return w;
            });

            if (totalWeight === 0) {
                // If everything is disliked, fallback to pure random or just reset
                return Math.floor(Math.random() * this.playlist.length);
            }

            let rnd = Math.random() * totalWeight;
            for (let i = 0; i < this.playlist.length; i++) {
                if (rnd < weights[i]) {
                    return i;
                }
                rnd -= weights[i];
            }
            return 0; // fallback
        }
        return 0;
    }

    playNext(userTriggered = false) {
        this.wantPlaying = true;
        const nextIdx = this.getNextTrackIndex();
        let track;

        if (nextIdx === 'birthday') {
            track = { name: "生辰吉乐", src: this.birthdayTrack };
            this.currentIndex = -1; // Reset or keep previous
        } else {
            this.currentIndex = nextIdx;
            track = this.playlist[this.currentIndex];
        }

        if (!track) return;

        const incoming = this.activeAudio === 'A' ? this.audioB : this.audioA;
        const outgoing = this.activeAudio === 'A' ? this.audioA : this.audioB;

        incoming.src = track.src;
        incoming.volume = this.isPlaying ? 0 : 1;

        // Update UI immediately
        const trackNameEl = document.getElementById('audio-track-name');
        if (trackNameEl) {
            trackNameEl.innerText = track.name || '未知曲目';
            trackNameEl.title = track.name || '未知曲目';
        }
        this.updateUI();
        this.emitState();

        incoming.play().then(() => {
            this.isPlaying = true;
            this.activeAudio = this.activeAudio === 'A' ? 'B' : 'A';

            this.updateMediaSession(track);
            this.updatePlayBtnState(true);
            this.emitState();
            this.saveState(true);

            // Crossfade
            this.crossfade(outgoing, incoming);
        }).catch(err => {
            console.warn('[研墨音频] 自动播放被阻拦，等待用户交互后重试:', err.message);
            this.updatePlayBtnState(false);
            this.isPlaying = false;

            // 静默处理：更新 UI 提示，不弹 alert
            const trackNameEl = document.getElementById('audio-track-name');
            if (trackNameEl) {
                trackNameEl.innerText = '轻触页面即可续奏';
                trackNameEl.title = err.message;
            }

            // 注册一次性交互监听，用户按下/点击/按键后立刻重试播放
            this.onceGesture(() => {
                if (!this.isPlaying) {
                    incoming.play().then(() => {
                        this.isPlaying = true;
                        this.activeAudio = this.activeAudio === 'A' ? 'B' : 'A';
                        this.updateMediaSession(track);
                        this.updatePlayBtnState(true);
                        if (trackNameEl) {
                            trackNameEl.innerText = track.name || '未知曲目';
                            trackNameEl.title = track.name || '未知曲目';
                        }
                        this.crossfade(outgoing, incoming);
                    }).catch(() => {
                        // 仍然失败则静默等待下次手动点播放按钮
                        if (trackNameEl) trackNameEl.innerText = '点击「奏」重试';
                    });
                }
            });
        });
    }

    crossfade(outgoing, incoming) {
        const steps = 20;
        const stepTime = this.fadeDuration / steps;
        const outgoingVolStep = outgoing.volume / steps;
        const incomingVolStep = 1.0 / steps;

        let currentStep = 0;

        if (this.fadeInterval) clearInterval(this.fadeInterval);

        this.fadeInterval = setInterval(() => {
            currentStep++;
            if (!outgoing.paused) {
                let newOutVol = outgoing.volume - outgoingVolStep;
                outgoing.volume = Math.max(0, newOutVol);
            }

            let newInVol = incoming.volume + incomingVolStep;
            incoming.volume = Math.min(1, newInVol);

            if (currentStep >= steps) {
                clearInterval(this.fadeInterval);
                outgoing.pause();
                outgoing.volume = 1; // Reset for next time
                incoming.volume = 1;
            }
        }, stepTime);
    }

    togglePlay() {
        if (this.isPlaying) {
            this.pause();
        } else {
            this.play();
        }
    }

    play() {
        if (!this.playlist || this.playlist.length === 0) {
            console.warn('[研墨音频] 播放列表为空，无法播放');
            return;
        }

        this.wantPlaying = true;

        const activeItem = this.activeAudio === 'A' ? this.audioA : this.audioB;
        // If no track loaded yet, or src is invalid, pick the first track
        if (!activeItem.src || activeItem.src === location.origin + '/' || activeItem.src.includes('undefined') || (activeItem.currentTime === 0 && activeItem.readyState === 0)) {
            this.playNext();
            return;
        }
        // Ensure volume is audible
        if (activeItem.volume === 0) {
            activeItem.volume = 1;
        }
        activeItem.play().then(() => {
            this.isPlaying = true;
            this.updatePlayBtnState(true);
            this.emitState();
            this.saveState(true);
        }).catch(err => {
            console.warn('[研墨音频] 播放受阻:', err.message);
            // If the source failed to load (e.g. 404), try next track
            if (activeItem.error) {
                console.warn('[研墨音频] 音频加载失败，尝试下一曲');
                this.playNext();
                return;
            }
            this.updatePlayBtnState(false);
            this.isPlaying = false;
            const tn = document.getElementById('audio-track-name');
            if (tn) tn.innerText = '轻触页面即可续奏';
        });
    }

    pause() {
        this.wantPlaying = false;
        const activeItem = this.activeAudio === 'A' ? this.audioA : this.audioB;
        activeItem.pause();
        this.isPlaying = false;
        this.updatePlayBtnState(false);
        this.emitState();
        this.saveState(true);
    }

    setupErrorHandlers() {
        // Handle audio load errors (404, network issues, unsupported format)
        const onError = (e) => {
            const audio = e.target;
            console.warn('[研墨音频] 音频加载失败:', audio.src, audio.error?.message || '未知错误');
            // Skip to next track on load failure
            if (this.isPlaying) {
                setTimeout(() => this.playNext(), 300);
            }
        };
        this.audioA.addEventListener('error', onError);
        this.audioB.addEventListener('error', onError);
    }

    setupListeners() {
        const onEnded = () => {
            this.playNext();
        };

        // We trigger crossfade BEFORE it actually ends if possible, but for simplicity,
        // the standard ended event is a good fallback. A better approach for seamless
        // is triggering slightly before ended.
        let lastEmit = 0;
        const onTimeUpdate = (e) => {
            const audio = e.target;
            if (audio.duration && !audio.isFadingOut && audio.currentTime > audio.duration - (this.fadeDuration / 1000)) {
                audio.isFadingOut = true;
                this.playNext();
                setTimeout(() => { audio.isFadingOut = false; }, this.fadeDuration + 500);
                return;
            }
            // 只转发当前前台音轨，且 200ms 节流，避免两处 UI 抖动
            if (audio !== this.getActiveAudio()) return;
            const now = Date.now();
            if (now - lastEmit > 200) {
                lastEmit = now;
                this.emitState();
                this.saveState();
            }
        };

        this.audioA.addEventListener('timeupdate', onTimeUpdate);
        this.audioB.addEventListener('timeupdate', onTimeUpdate);
        this.audioA.addEventListener('ended', onEnded);
        this.audioB.addEventListener('ended', onEnded);
    }

    updatePlayBtnState(isPlaying) {
        const btn = document.getElementById('audio-play-btn');
        if (!btn) return;
        if(isPlaying) {
            btn.innerText = '息';
        } else {
            btn.innerText = '奏';
        }
    }

    updateMediaSession(track) {
        if ('mediaSession' in navigator) {
            navigator.mediaSession.metadata = new MediaMetadata({
                title: track.name || '未知曲目',
                artist: '研墨音频引擎',
                album: '本地专注曲库'
            });

            navigator.mediaSession.setActionHandler('play', () => this.play());
            navigator.mediaSession.setActionHandler('pause', () => this.pause());
            navigator.mediaSession.setActionHandler('nexttrack', () => this.playNext(true));
        }
    }

    /* ── 播放器 UI 状态：书案长条与右下迷你版共用 ──────────────── */
    getActiveAudio() {
        return this.activeAudio === 'A' ? this.audioA : this.audioB;
    }

    getDuration() {
        const a = this.getActiveAudio();
        return (a && isFinite(a.duration)) ? a.duration : 0;
    }

    getState() {
        const a = this.getActiveAudio();
        return {
            currentTime: a ? (a.currentTime || 0) : 0,
            duration: this.getDuration(),
            isPlaying: this.isPlaying,
            mode: this.mode,
            track: this.getCurrentTrack()
        };
    }

    emitState() {
        try {
            document.dispatchEvent(new CustomEvent('yanmo:audio', { detail: this.getState() }));
        } catch (e) { /* 无 CustomEvent 的老环境静默降级 */ }
    }

    seek(seconds) {
        const a = this.getActiveAudio();
        if (!a || !isFinite(a.duration) || a.duration <= 0) return;
        a.currentTime = Math.min(Math.max(seconds, 0), a.duration);
        this.emitState();
        this.saveState(true); // 拖完进度立刻落盘，切页不丢
    }

    /* ── 跨页续播 ──────────────────────────────────────────────── */
    // 快照：{src, index, currentTime, isPlaying, mode, volume, savedAt}
    // 页面隐藏/卸载时立即落盘；播放中每秒落一次，最多丢 1s。
    bindStatePersistence() {
        window.addEventListener('pagehide', () => this.saveState(true));
        document.addEventListener('visibilitychange', () => {
            if (document.visibilityState === 'hidden') this.saveState(true);
        });
    }

    saveState(force) {
        const now = Date.now();
        if (!force && now - this.lastSave < 1000) return;
        this.lastSave = now;
        const a = this.getActiveAudio();
        if (!a || !a.src) return;
        const track = this.getCurrentTrack();
        const snapshot = {
            src: track ? track.src : a.src,
            index: this.currentIndex,
            currentTime: a.currentTime || 0,
            isPlaying: this.isPlaying,
            wantPlaying: this.wantPlaying,
            mode: this.mode,
            volume: a.volume,
            savedAt: now
        };
        try { sessionStorage.setItem(this.STATE_KEY, JSON.stringify(snapshot)); } catch (e) { /* 隐私模式静默 */ }
    }

    restoreState() {
        let raw = null;
        try { raw = JSON.parse(sessionStorage.getItem(this.STATE_KEY) || 'null'); } catch (e) { return; }
        if (!raw || !raw.src) return;
        // 超过 6 小时的旧快照丢弃，避免隔天打开还跳回上次
        if (raw.savedAt && Date.now() - raw.savedAt > 6 * 3600 * 1000) return;

        let idx = -1;
        if (typeof raw.index === 'number' && this.playlist[raw.index] && this.playlist[raw.index].src === raw.src) {
            idx = raw.index;
        } else {
            idx = this.playlist.findIndex(t => t.src === raw.src);
        }
        if (idx < 0) return;

        this.currentIndex = idx;
        this.mode = raw.mode || this.mode;

        const track = this.playlist[idx];
        const incoming = this.getActiveAudio(); // 初始为 A
        incoming.src = track.src;
        incoming.volume = typeof raw.volume === 'number' ? raw.volume : 1;

        const seekTo = Math.max(0, raw.currentTime || 0);

        // 老快照没有 wantPlaying 字段时退回 isPlaying
        const shouldPlay = raw.wantPlaying !== undefined ? raw.wantPlaying : raw.isPlaying;
        // 记住「想放」的意图：即使这一页被自动播放策略拦住，
        // 下一次落盘/下一页仍应继续尝试，而不是被记成用户暂停。
        this.wantPlaying = !!shouldPlay;

        const resume = () => {
            try { if (seekTo > 0) incoming.currentTime = seekTo; } catch (e) { /* metadata 未就绪 */ }
            if (!shouldPlay) {
                this.isPlaying = false;
                this.updatePlayBtnState(false);
                this.emitState();
                return;
            }
            this.resumeFromGesture(incoming);
        };

        if (incoming.readyState >= 1) {
            resume();
        } else {
            incoming.addEventListener('loadedmetadata', resume, { once: true });
        }
    }

    /**
     * 浏览器自动播放策略：新文档里 play() 通常会被拦。
     * 挂一次性手势监听（按下/按键/点击/触摸任意一种），
     * 用户进入新页面的第一个动作就续上音乐，不再需要专门去点播放键。
     */
    onceGesture(fn) {
        const events = ['pointerdown', 'keydown', 'click', 'touchstart'];
        const handler = () => {
            events.forEach((ev) => document.removeEventListener(ev, handler, true));
            fn();
        };
        events.forEach((ev) => document.addEventListener(ev, handler, true));
    }

    // 先按原状态尝试续播；被自动播放策略拦截则等一次用户手势
    resumeFromGesture(audio) {
        audio.play().then(() => {
            this.isPlaying = true;
            this.updatePlayBtnState(true);
            this.emitState();
        }).catch(() => {
            this.isPlaying = false;
            this.updatePlayBtnState(false);
            this.emitState();
            this.onceGesture(() => {
                audio.play().then(() => {
                    this.isPlaying = true;
                    this.updatePlayBtnState(true);
                    this.emitState();
                }).catch(() => { /* 仍失败则等用户点播放键 */ });
            });
        });
    }

    getCurrentTrack() {
        if (this.currentIndex === -1 || this.currentIndex === 'birthday') return null;
        return this.playlist[this.currentIndex];
    }

    updateUI() {
        // UI for rating
        const track = this.getCurrentTrack();
        if (track) {
            const currentRating = this.ratings[track.src] || 'neutral';

            const btnLike = document.getElementById('btn-rate-like');
            const btnDislike = document.getElementById('btn-rate-dislike');

            if (btnLike && btnDislike) {
                btnLike.classList.toggle('text-seal', currentRating === 'like');
                btnLike.classList.toggle('text-ink-pale', currentRating !== 'like');

                btnDislike.classList.toggle('text-ink-dark', currentRating === 'dislike');
                btnDislike.classList.toggle('text-ink-pale', currentRating !== 'dislike');
            }
        }

        // UI for mode
        const modeIcon = document.getElementById('audio-mode-icon');
        if (modeIcon) {
            if (this.mode === 'shuffle') {
                modeIcon.innerText = '散';
                modeIcon.parentNode.setAttribute('data-tip', '散 (权重随机)');
            } else if (this.mode === 'list') {
                modeIcon.innerText = '顺';
                modeIcon.parentNode.setAttribute('data-tip', '顺 (列表循环)');
            } else {
                modeIcon.innerText = '定';
                modeIcon.parentNode.setAttribute('data-tip', '定 (单曲循环)');
            }
        }
    }
}

window.YanMoAudioEngine = YanMoAudioEngine;
window.initYanMoAudioEngine = () => {
    if (!window.audioEngine) {
        window.audioEngine = new YanMoAudioEngine();
    }
};
} // end guard: if (!window.YanMoAudioEngine)
