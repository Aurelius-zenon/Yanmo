// YanMo Audio Engine — White noise / ambient player
class YanMoAudioEngine {
    constructor() {
        this.audioA = new Audio();
        this.audioB = new Audio();
        this.current = this.audioA;
        this.next = this.audioB;
        this.tracks = [];
        this.currentIndex = -1;
        this.mode = localStorage.getItem('yanmo-audio-mode') || 'list';
        this.ratings = JSON.parse(localStorage.getItem('yanmo-audio-ratings') || '{}');
        this.isPlaying = false;
        this.fadeDuration = 2000;

        [this.audioA, this.audioB].forEach(a => {
            a.addEventListener('ended', () => this.playNext());
        });
    }

    setTracks(tracks) {
        this.tracks = tracks;
        if (tracks.length > 0 && this.currentIndex === -1) {
            this.currentIndex = 0;
        }
    }

    play() {
        if (this.tracks.length === 0) return;
        this.current.src = this.tracks[this.currentIndex].src;
        this.current.volume = 0;
        this.current.play().then(() => {
            this._fadeIn(this.current);
            this.isPlaying = true;
            this._updateUI();
        }).catch(() => {});
    }

    pause() {
        this._fadeOut(this.current, () => {
            this.current.pause();
            this.isPlaying = false;
            this._updateUI();
        });
    }

    toggle() {
        this.isPlaying ? this.pause() : this.play();
    }

    playNext() {
        if (this.mode === 'single') {
            this.current.currentTime = 0;
            this.current.play();
            return;
        }
        if (this.mode === 'shuffle') {
            this.currentIndex = Math.floor(Math.random() * this.tracks.length);
        } else {
            this.currentIndex = (this.currentIndex + 1) % this.tracks.length;
        }
        // Crossfade
        [this.current, this.next] = [this.next, this.current];
        this.play();
    }

    setMode(mode) {
        this.mode = mode;
        localStorage.setItem('yanmo-audio-mode', mode);
    }

    rate(trackIndex, rating) {
        this.ratings[trackIndex] = rating;
        localStorage.setItem('yanmo-audio-ratings', JSON.stringify(this.ratings));
    }

    _fadeIn(audio, duration) {
        duration = duration || this.fadeDuration;
        const step = 50;
        const increment = step / duration;
        const fade = setInterval(() => {
            if (audio.volume < 1 - increment) {
                audio.volume += increment;
            } else {
                audio.volume = 1;
                clearInterval(fade);
            }
        }, step);
    }

    _fadeOut(audio, callback) {
        const step = 50;
        const decrement = step / this.fadeDuration;
        const fade = setInterval(() => {
            if (audio.volume > decrement) {
                audio.volume -= decrement;
            } else {
                audio.volume = 0;
                clearInterval(fade);
                if (callback) callback();
            }
        }, step);
    }

    _updateUI() {
        const btn = document.getElementById('audio-toggle');
        if (btn) btn.textContent = this.isPlaying ? '⏸' : '▶';
        const name = document.getElementById('audio-track-name');
        if (name && this.tracks[this.currentIndex]) {
            name.textContent = this.tracks[this.currentIndex].name;
        }
    }
}

window.yanmoAudio = new YanMoAudioEngine();
