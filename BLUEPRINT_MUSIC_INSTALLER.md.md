# Blueprint Arsitektur: Laguku Music Installer (`com.laguku.installer`)

Aplikasi pendamping Android native untuk mengunduh audio dalam 5 pilihan format, menanamkan metadata sampul album resolusi tinggi beserta lirik 3 lapis tersinkronisasi, dan memasangnya langsung ke pustaka pemutar **Laguku** (`com.laguku.player`).

---

## 1. Tujuan & Prinsip Desain

- **Satu Pipa Pemasangan Otomatis:** Pengguna menempelkan tautan atau mencari judul lagu, memilih format audio, lalu aplikasi menangani pengunduhan, konversi, penanaman tag, penyusunan lirik 3 lapis, hingga pemindaian `MediaStore` dalam satu alur tanpa perlu memindahkan file secara manual.
- **Kompatibilitas Penuh dengan Laguku:** Setiap file yang terpasang langsung memenuhi spesifikasi pembaca lirik `Laguku` (prioritas `.ttml` -> `.lrc` -> tag tertanam `LYRICS` / `USLT` / `SYLT`).
- **Estetika Konsisten (Apple Liquid Glass):** Mengusung bahasa visual kaca cair yang selaras dengan `Laguku` (kartu mengambang transparan dengan *directional rim light* 135 derajat, tipografi tajam kontras tinggi, dan animasi progres berbasis pegas).

---

## 2. Dukungan 5 Format Audio & Spesifikasi Tagging

| Format | Ekstensi | Profil Kualitas | Kontainer Metadata | Penanaman Sampul & Lirik |
| :--- | :--- | :--- | :--- | :--- |
| **FLAC** | `.flac` | Lossless 16-bit / 24-bit | Vorbis Comment + Picture Block | `METADATA_BLOCK_PICTURE` + tag `LYRICS` + sidecar `.lrc` |
| **MP3** | `.mp3` | CBR 320 kbps (LAME) | ID3v2.4 (UTF-8) | Frame `APIC` + `SYLT` (per baris/kata) + `USLT` + sidecar `.lrc` |
| **M4A / AAC** | `.m4a` | AAC-LC 256 kbps / ALAC | MP4 / iTunes Atoms | Atom `covr` + atom `©lyr` + sidecar `.lrc` |
| **OPUS** | `.opus` | VBR 160 kbps (Transparan) | Ogg Vorbis Comment | `METADATA_BLOCK_PICTURE` + tag `LYRICS` + sidecar `.lrc` |
| **WAV** | `.wav` | Uncompressed PCM 16-bit | RIFF INFO + ID3v2 Chunk | Chunk `id3 ` (`APIC` + `USLT`) + wajib sidecar `.lrc` |

---

## 3. Mesin Lirik 3 Lapis (*3-Layer Lyric Engine*)

Setiap baris lirik tersinkronisasi disusun dalam struktur 3 tingkat pada stempel waktu yang seragam agar langsung terurai rapi di layar lirik `Laguku`:

1. **Lapisan 1 - Lirik Asli:** Teks bahasa sumber (termasuk stempel waktu per kata `<mm:ss.xx>` apabila tersedia untuk efek sapuan cahaya).
2. **Lapisan 2 - Romanisasi:** Transliterasi otomatis (Pinyin untuk Mandarin, Romaji untuk Jepang, Revised Romanization untuk Korea) bila aksara asli menggunakan huruf non-Latin; dilewati otomatis jika lirik asli sudah beraksara Latin.
3. **Lapisan 3 - Terjemahan Bahasa Indonesia:** Terjemahan kontekstual per baris yang sejajar dengan stempel waktu baris utama.

### Contoh Format Keluaran `.lrc` & Tag Tertanam
```lrc
[ti:Judul Lagu]
[ar:Nama Artis]
[al:Nama Album]
[by:Laguku Music Installer]

[00:14.20] <00:14.20> 너의 <00:14.85> 목소리가 <00:15.60> 들려
[00:14.20] Neoui moksoriga deullyeo
[00:14.20] Suaramu terdengar olehku
```

---

## 4. Pipa Kerja Pemasangan (*Music Installer Pipeline*)

1. **Resolusi Sumber & Metadata (`MetadataResolver`):**
   - Mengambil judul bersih, nama artis utama, nama album, tahun rilis, dan URL sampul album resolusi tinggi (`>= 1000x1000 px`, dipangkas rasio 1:1 persegi).
2. **Pencarian & Penyusunan Lirik (`ThreeLayerLyricBuilder`):**
   - Mengambil lirik tersinkronisasi dari sumber terbuka (seperti LRCLIB API), melakukan normalisasi stempel waktu, menyusun lapisan romanisasi + terjemahan Indonesia, dan menyimpannya ke memori kerja.
3. **Unduh & Transcoding Audio (`AudioPipelineWorker`):**
   - Menjalankan proses unduh dan konversi format (FLAC, MP3, M4A, OPUS, atau WAV) di `ForegroundService` dengan notifikasi progres *real-time* agar tidak terhenti saat layar mati.
4. **Injeksi Metadata & Pemasangan ke Pustaka (`LibraryInstaller`):**
   - Menulis tag judul, artis, album, sampul persegi, dan lirik 3 lapis langsung ke header file audio.
   - Menyimpan file audio final beserta file sidecar `.lrc` ke direktori publik `/storage/emulated/0/Music/Laguku/` menggunakan `MediaStore.Audio.Media` (kompatibel Android 10 sampai 15 tanpa izin root).
   - Memanggil `MediaScannerConnection.scanFile()` agar database audio Android segera memperbarui indeksnya.
   - Menampilkan kartu status selesai dengan tombol aksi cepat **"Putar di Laguku"** (`Intent` ke `com.laguku.player`).

---

## 5. Struktur Direktori Proyek

```text
laguku-installer/
├── app/src/main/kotlin/com/laguku/installer/
│   ├── MainActivity.kt                  # Antarmuka utama Liquid Glass (Input URL/Cari, Pemilih 5 Format, Antrean)
│   ├── model/
│   │   ├── AudioFormat.kt               # Enum 5 format (FLAC, MP3, M4A, OPUS, WAV) & profil bitrate
│   │   └── InstallTask.kt               # State antrean unduhan, progres konversi, dan hasil pemasangan
│   ├── lyrics/
│   │   ├── LyricFetcher.kt              # Klien HTTP ringan pengambil lirik sinkron (LRCLIB)
│   │   ├── RomanizerEngine.kt           # Modul transliterasi non-Latin ke alfabet Latin
│   │   └── ThreeLayerLyricFormatter.kt  # Penyusun format 3 lapis (.lrc & tag tertanam)
│   ├── tagger/
│   │   ├── FlacVorbisTagger.kt          # Penulis blok Vorbis Comment & Picture pada FLAC/OPUS
│   │   ├── Id3v2Tagger.kt               # Penulis frame ID3v2.4 (TIT2, TPE1, APIC, USLT, SYLT) pada MP3/WAV
│   │   └── Mp4AtomTagger.kt             # Penulis atom metadata & sampul pada M4A
│   ├── installer/
│   │   ├── MusicInstallService.kt       # ForegroundService untuk unduhan stabil di latar belakang
│   │   └── MediaStoreInstaller.kt       # Penulis file ke Music/Laguku/ + trigger MediaScannerConnection
│   └── ui/
│       └── LiquidGlassCardView.kt       # Komponen kartu kaca cair & bilah progres pegas
└── app/src/test/kotlin/com/laguku/installer/
    ├── ThreeLayerLyricFormatterTest.kt  # Pengujian susunan 3 lapis & stempel waktu
    ├── TaggerBinaryFormatTest.kt        # Verifikasi struktur header Vorbis, ID3v2, dan MP4 atom
    └── AudioFormatSpecTest.kt           # Validasi ekstensi, MIME type, dan profil 5 format
```

---

## 6. Kriteria Verifikasi & Keamanan

- **Kebersihan Penyimpanan:** Seluruh file sementara di `cacheDir` wajib dihapus otomatis setelah file final berhasil dipasang ke `Music/Laguku/`.
- **Integritas File:** File audio hasil pemasangan lolos pembacaan metadata oleh `MediaMetadataRetriever` Android dan langsung memunculkan sampul serta lirik 3 lapis saat dibuka di `com.laguku.player`.
- **Unit Test & Build:** 100% unit test JVM untuk parser/formatter lirik 3 lapis dan writer tag biner lulus sebelum kompilasi APK.