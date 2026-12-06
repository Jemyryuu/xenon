# Xenon

CLI Python untuk Hackathon 303: mengambil bukti publik dari satu seed domain,
menyusun dossier, mengaudit rujukan halamannya, menyiapkan laporan abuse,
memeriksa status pasca-tindakan, dan mengirim paket. `probe` mengisi manifest,
`build` merender `dossier.pdf` dan `claims.json`, `audit` memeriksa paket,
`report` menyusun laporan, `track` mengecek efek tindakan, `send` mengirim
paket, `ai` menganalisis dengan Netra, `keys` mengecek konfigurasi.

## Jalankan di VM

Gunakan Python 3.12 atau lebih baru. Contoh ini memakai shell Linux.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r requirements.txt
cp .env.example .env          # isi key yang perlu
python xenon.py keys          # cek key, tool, browser
mkdir -p local
python xenon.py probe contoh.xyz out/contoh \
  --team Xenon --ai-used "DeepSeek Uncensored via Netra"
python xenon.py audit out/contoh/submission
python xenon.py build local/manifest.json out/submission-01
python -m unittest discover -s tests -v
```

`playwright install` tidak wajib: probe memakai browser yang sudah terpasang
(Edge/Chrome) atau browser kustom lewat `--cdp-url`.

Runbook lengkap end-to-end ada di [RUNBOOK.md](RUNBOOK.md).

Simpan manifest sebelum menjalankan `build`. Pilih satu folder output baru
untuk setiap paket. `local/` dan `out/` diabaikan Git.

## VM GCP Ubuntu + 2 emulator Android

Emulator butuh KVM, jadi VM harus dibuat dengan nested virtualization:

```sh
gcloud compute instances create xenon-vm \
  --zone=asia-southeast2-a \
  --machine-type=n2d-standard-8 \
  --image-family=ubuntu-2404-lts-amd64 --image-project=ubuntu-os-cloud \
  --boot-disk-size=80GB --boot-disk-type=pd-balanced \
  --maintenance-policy=TERMINATE \
  --enable-nested-virtualization
```

Setelah SSH, pastikan akselerasi ada (dua-duanya harus keluar):

```sh
ls -l /dev/kvm
grep -cE 'vmx|svm' /proc/cpuinfo
```

Kalau `n2d` tidak tersedia di zona itu, ganti ke `n2-standard-8`. `e2-*` tidak
bisa dipakai karena tidak mendukung nested virtualization. Untuk 2 emulator
paralel, minimal 8 vCPU / 32 GB. Versi paling murah: `n2d-standard-8` SPOT
(`--provisioning-model=SPOT --instance-termination-action=STOP`), atau
`n2d-standard-4` + satu emulator dengan probe berurutan (baca `RUNBOOK.md`).

```sh
sudo apt-get update && sudo apt-get install -y python3-venv git
git clone <repo> ~/xenon && cd ~/xenon
python3 -m venv .venv && . .venv/bin/activate
python -m pip install -r requirements.txt
cp .env.example .env && nano .env      # isi NETRA_API_KEY dll
python xenon.py keys

chmod +x scripts/*.sh
scripts/android_setup.sh               # SDK + AVD xenon1 & xenon2
scripts/emulators.sh start             # nyalakan dua emulator, tunggu boot

# pasang/buka browser kustom di tiap emulator
adb -s emulator-5554 install -r browser.apk
adb -s emulator-5554 shell am start -n <paket>/<activity>
adb -s emulator-5556 install -r browser.apk
adb -s emulator-5556 shell am start -n <paket>/<activity>

scripts/emulators.sh forward           # DevTools -> 9223 & 9224
scripts/emulators.sh status
```

Kalau nama socket DevTools browser kustom bukan `*devtools_remote*`, set
manual: `SOCKET1=... SOCKET2=... scripts/emulators.sh forward`.

Jalankan dua probe paralel, satu emulator per target:

```sh
scripts/probe_pair.sh slot-satu.xyz slot-dua.xyz

python xenon.py ai out/slot-satu.xyz
python xenon.py report out/slot-satu.xyz --contact ketua@tim.id
python xenon.py track out/slot-satu.xyz --block-dns 180.131.144.144 \
  --build out/slot-satu.xyz/submission-final
python xenon.py send out/slot-satu.xyz/submission-final --to panitia@alamat.tld --zip
```

Skripnya ada di `scripts/`: `android_setup.sh`, `emulators.sh`, `probe_pair.sh`.

### Browser Cinder (DOM + screenshot lewat MCP)

Cinder di `cinder-mcp-browser` punya MCP server sendiri (default port 8789).
Probe bisa memakainya sebagai backend render: `browser_open` (DOM snapshot),
`browser_eval` (`document.documentElement.outerHTML`), dan `browser_screenshot`
(PNG), lalu tab ditutup lagi.

```sh
# setiap emulator: forward port Cinder MCP dari device ke host
adb -s emulator-5554 forward tcp:8789 tcp:8789
adb -s emulator-5556 forward tcp:8790 tcp:8789
curl -s http://127.0.0.1:8789/health

# probe lewat Cinder
python xenon.py probe domain.xyz out/domain \
  --cinder-url http://127.0.0.1:8789/mcp --wait-ms 3000

# kalau Cinder memakai Bearer token
python xenon.py probe domain.xyz out/domain \
  --cinder-url http://127.0.0.1:8789/mcp --cinder-token <token>

# dua probe paralel, dua emulator
BACKEND=cinder scripts/probe_pair.sh slot-satu.xyz slot-dua.xyz
```

Urutan backend di probe: Cinder (`--cinder-url`) → Playwright/CDP (`--cdp-url`)
→ Edge/Chrome headless → `urllib`.

## Keamanan VM

Aktivitasnya read-only terhadap halaman publik dan tujuannya pelaporan, tapi
tetap perlakukan VM sebagai mesin yang memproses data sensitif.

- **Read-only by default.** `probe` hanya GET: tanpa login, tanpa POST, tanpa
  eksploit, tanpa brute force. Jangan pernah memakai kredensial yang ditemukan
  di `.env` target.
- **DEEP_WRITE opt-in.** Cuma `--write` yang mengizinkan satu penulisan minimal:
  berkas bernama unik, tidak menimpa apa pun, diverifikasi lewat GET, lalu
  dihapus dan dicek 404. Klaim hanya dibuat kalau kondisi awal pulih. Kalau
  panitia melarang sama sekali, jangan pakai `--write`.
- **Isolasi.** VM ini khusus lomba: jangan simpan data pribadi/kantor di
  dalamnya. Browser kustom jalan di emulator (sandbox Android), tapi tetap
  anggap halaman jahat sebagai risiko; jalankan sebagai user non-root dan
  jangan login ke layanan pribadi dari browser itu.
- **Jaringan.** Jangan buka port adb dan CDP ke internet. Emulator bind ke
  localhost dan `adb forward` juga localhost; pastikan GCP firewall tidak punya
  rule 5554/5556 atau 9223/9224, dan SSH sebaiknya lewat IAP.
- **Key.** `chmod 600 .env smtp.json`. Pakai key Netra/SMTP khusus lomba, bukan
  akun pribadi atau kantor.
- **Data.** `out/` memuat nomor rekening, nama, kadang data pribadi pihak
  ketiga. Jangan dipublikasikan di luar kanal lomba; snapshot terenkripsi dan
  hapus VM setelah selesai.
- **Egress pihak ketiga.** `urlscan.io`, Shodan, Censys, dan Netra menerima
  domain/IP/ringkasan bukti. Pakai `--no-enrich` atau lewati `ai` kalau tidak
  mau data itu keluar.
- **Rate dan biaya.** Probe punya jeda 0,15 detik dan daftar path terbatas;
  `--enum` menambah ~80 GET (jeda 0,1 detik) dan tetap tidak boleh dijalankan
  puluhan kali paralel ke satu target. Set budget alert dan matikan VM saat
  tidak dipakai.
- **Kalau ada komplain.** Kalau hosting/ASN/panitia menegur, hentikan probe dan
  simpan log; komunikasi lewat kanal resmi.

## Alur otomatis

Satu paket submission selalu dua berkas: `dossier.pdf` dan `claims.json`.

1. `probe <domain> <dir>` → `manifest.json` + `raw/` + `screens/`. Semua klaim
   hanya dibuat kalau buktinya benar-benar cocok.
2. `build` membaca manifest lalu merender `dossier.pdf`: cover, Metode,
   pernyataan integritas, blok `claims.json` di dalam PDF, dan satu halaman bukti
   per klaim (tabel field + kutipan + screenshot).
3. Nomor halaman klaim tidak dihitung manual: `build` membaca penanda
   `Klaim: <KODE>` dari lapisan teks PDF, lalu merender ulang sampai nomor
   halaman stabil (blok claims ikut menggeser halaman, jadi ini loop).
4. `build` menulis `claims.json` berisi metadata + daftar klaim + `evidence_page`,
   lalu langsung menjalankan audit internal.
5. `audit <submission>` mengecek ulang secara mandiri: PDF ≤25 MB, punya text
   layer, kode unik, dan setiap `evidence_page` menunjuk halaman yang benar.
6. `report` menambah klaim `ACT_*` dari tiket nyata dan `track` menambah klaim
   efek; keduanya bisa langsung `--build` untuk membuat paket baru.

Per handbook, submission dikirim lewat halaman Submit di imphnen.dev. Kalau tim
kalian memang harus mengirim dua berkas itu ke alamat email tertentu, pakai
`send`.

## API key dan konfigurasi

Salin `.env.example` menjadi `.env`, isi yang perlu, lalu cek statusnya:

```sh
cp .env.example .env        # PowerShell: Copy-Item .env.example .env
python xenon.py keys
python xenon.py keys --smtp-example
```

`xenon.py` memuat `.env` dari folder kerja dan folder script, tanpa menimpa
variabel yang sudah ada di shell. Nilai key tidak pernah ditampilkan.

| Key | Dipakai untuk |
| --- | --- |
| `NETRA_API_KEY` | Command `ai` (DeepSeek Uncensored via `api.netra.sh`) |
| `SHODAN_API_KEY` | Metadata host Shodan saat `probe` |
| `CENSYS_API_TOKEN` | Metadata host Censys saat `probe` |
| `URLSCAN_API_KEY` | Opsional; pencarian urlscan sudah jalan tanpa key |
| `XENON_SMTP_*` | `report --send` dan `send` |

Alternatif tanpa `.env`, set langsung di shell:

```sh
# Linux/macOS
export NETRA_API_KEY="isi-key"

# Windows PowerShell
$env:NETRA_API_KEY = "isi-key"
```

Analisis bukti dengan AI wajib hackathon:

```sh
python xenon.py ai out/contoh --build out/contoh/submission-ai

# beberapa paket sekaligus, berurutan (aman saat Netra sibuk)
python xenon.py ai out/a out/b out/c --gap 30 --retries 8 --retry-wait 10
```

Hasilnya ditulis ke `raw/ai-analysis.md`, model dicatat ke `ai_used`, dan
paketnya dibangun ulang. AI hanya memberi saran; klaim tetap ditinjau manual.

Kalau Netra membalas "no capacity became free before the queue timeout", CLI
akan retry dengan backoff (default 5x, 5 detik, naik dua kali lipat) dan
menghormati `Retry-After`. Opsi: `--retries`, `--retry-wait`, `--gap`,
`--max-tokens` (biar jawaban ringkas), `--dry-run` (cetak prompt tanpa memanggil
API). Jalankan paket **berurutan**, jangan paralel, supaya tidak menumpuk di
antrean.

Jangan commit `.env` (sudah ada di `.gitignore`) dan jangan pernah menempelkan
key ke `manifest.json`, dossier, atau grup WhatsApp.

## Probe

`probe` mengambil `https://<domain>/` (mundur ke HTTP bila TLS gagal), membaca
respons, lalu menulis `manifest.json`, salinan mentah di `raw/`, tangkapan layar
di `screens/`, dan langsung menjalankan `build` ke `<output>/submission/`.
Tidak ada permintaan yang mengubah situs target.

```sh
python xenon.py probe contoh.xyz out/contoh --timeout 8 --max-mirrors 10
```

Halaman dirender dengan browser sungguhan bila tersedia, jadi isi yang dibuat
JavaScript ikut terbaca. Urutannya: Playwright/CDP ke browser Anda, lalu
Edge/Chrome yang terpasang, lalu fallback `urllib`. Untuk emulator Android atau
browser kustom dengan DevTools, jalankan browser itu dengan port debug lalu:

```sh
python xenon.py probe contoh.xyz out/contoh \
  --cdp-url http://127.0.0.1:9222 --mobile --wait-ms 3000
```

Yang dikumpulkan bila tersedia dan lolos pemeriksaan tanda tangan:

- header aktif, IP, ASN (RIPE Stat), NS/TXT/MX/CNAME (DoH), RDAP, SAN sertifikat
- subdomain dari `subfinder` bila terpasang, atau crt.sh; ringkasan `dnsx` bila ada
- urlscan.io (tanpa API key) dan Shodan/Censys bila env key diisi
- kata kunci judi beserta cuplikan konteksnya, dari teks yang sudah dirender
- link alternatif/mirror yang diambil ulang, dengan sinyal favicon (mmh3),
  pelacak, sertifikat, NS, judul, atau pola nama; screenshot massal tiap mirror
- rekening bank, e-wallet, QRIS/NMID, dan prefix VA pada halaman deposit
- ad network, ID pelacak (GA/GTM/AdSense/Meta/TikTok), rantai redirect, APK
- path terbuka: `.git` (HEAD, config, index, refs), `.env` varian, directory
  listing, sourcemap, log, phpMyAdmin/Adminer, dump `.sql`/`.zip`/`.gz`/`.rar`
- `--enum`: enumerasi ~80 jalur umum (admin, config, backup, panel, API, kredensial)
  secara read-only; yang cocok tanda tangan ikut jadi bukti, sisanya tercatat di
  `raw/enumeration.txt`
- WebDAV `PROPFIND` untuk daftar isi direktori, dan rekonstruksi sumber dari
  sourcemap (`sourcesContent`) → `DEEP_SOURCE` + arsip ber-hash
- ringkasan dump SQL (tabel + perkiraan jumlah baris) → `DEEP_DATA`
- uji tulis DEEP_WRITE, hanya kalau diaktifkan `--write`: buat berkas bernama
  unik, verifikasi isi lewat GET, hapus, lalu pastikan URL kembali 404. Kalau
  pemulihan tidak terverifikasi, klaim tidak dibuat.
- klaim legal/18+ plus aturan `LEGAL_INCONSISTENT`: lisensi tanpa nomor,
  tautan regulator bukan domain resmi, atau badan hukum pembayaran berbeda
  dari entitas di halaman legal; semuanya tetap untuk ditinjau manual
- tangkapan layar homepage, halaman deposit, dan mirror

Batasnya: tidak login, tidak melewati CAPTCHA, dan satu kali pengambilan tidak
menangkap rotasi domain. Semua klaim hasil probe tetap wajib ditinjau manual;
`EVID_BASIC` hanya diklaim bila screenshot benar-benar terbentuk.

Flag lain: `--no-screenshot`, `--no-browser`, `--write` (aktifkan uji tulis
DEEP_WRITE; default mati), `--enum` (enumerasi jalur read-only), `--cinder-url`
+ `--cinder-token` (render lewat MCP Cinder), `--no-enrich`
(tanpa DNS/RDAP/TLS/urlscan), `--insecure` (paksa abaikan verifikasi sertifikat;
sertifikat lemah juga diulang otomatis), `--max-hops`, `--base-url`,
`--no-build`, `--category`, `--submission-id`, `--contact`. Variabel env:
`SHODAN_API_KEY`, `CENSYS_API_TOKEN`.

## Laporan dan tindakan

`report` menyusun draft laporan abuse dari `manifest.json` (teks + `.eml`), dan
bisa mengirim lewat SMTP lalu mencatat nomor tiket ke manifest.

```sh
python xenon.py report out/contoh --contact ketua@tim.id
python xenon.py report out/contoh --target registrar --send --smtp smtp.json
python xenon.py report out/contoh --record ACT_TICKET=HS-2291-XYZ --build out/contoh/submission-act
```

Target yang dideteksi otomatis: `registrar` (email abuse RDAP), `komdigi`
(aduankonten.id), `payment` (kalau ada klaim `PAY_*`), `ads`, dan `store`
(kalau ada `ADS_*`). Tambah tujuan sendiri dengan `--to`. Konfigurasi SMTP lewat
`--smtp smtp.json` atau env `XENON_SMTP_HOST`, `XENON_SMTP_PORT`,
`XENON_SMTP_USER`, `XENON_SMTP_PASSWORD`, `XENON_SMTP_FROM`, `XENON_SMTP_SSL`.
Hanya email yang dikirim; form web tetap manual, tapi draftnya sudah disiapkan.

`track` memeriksa ulang status domain pasca-tindakan dan menambah klaim efek
bila memenuhi syarat: `ACT_NXDOMAIN` untuk NXDOMAIN/5xx, `ACT_BLOCK` untuk
halaman blokir Indonesia, lalu `ACT_MULTIRAIL`/`ACT_FULL` dihitung dari klaim
yang sudah ada.

```sh
python xenon.py track out/contoh --block-dns 180.131.144.144 --build out/contoh/submission-track
```

`ACT_NXDOMAIN`/`ACT_BLOCK` hanya ditambahkan setelah ada minimal satu klaim
`ACT_*` lain di manifest, supaya status tidak diklaim tanpa tindakan. Pakai
`--force` kalau tindakannya dicatat di luar tool. Nomor tiket, nomor aduan, dan
status blokir tidak pernah dibuat-buat: `--record` hanya mencatat nilai yang
kalian isi, dan `track` hanya melaporkan apa yang benar-benar terlihat saat
diperiksa.

## Kirim paket ke email

`send` menjalankan `audit` dulu, baru melampirkan `dossier.pdf` dan
`claims.json` (atau satu `.zip`) ke email tujuan.

```sh
python xenon.py send out/contoh/submission --to panitia@alamat.tld --smtp smtp.json
python xenon.py send out/contoh/submission --to panitia@alamat.tld --zip
python xenon.py send out/contoh/submission --to panitia@alamat.tld --eml out/contoh/outgoing.eml
```

`--eml` menulis suratnya ke file tanpa mengirim; pakai ini kalau pengiriman
ditangani MCP email/AI agent. `--zip` berguna kalau ada batas ukuran lampiran.
SMTP memakai config yang sama seperti `report` (`--smtp` atau env
`XENON_SMTP_*`).

## Contoh manifest

Simpan sebagai `local/manifest.json`. Ganti nilai ilustrasi dengan hasil
review tim. Catat layanan AI hanya jika benar-benar dipakai.

```json
{
  "submission_id": "SUB-TEST",
  "team": "Xenon",
  "seed_domain": "example.com",
  "category_claim": "tidak_yakin",
  "found_at": "2026-12-06T09:00:00+07:00",
  "summary": "Contoh cara mendokumentasikan satu halaman publik.",
  "tools_used": ["Browser Android"],
  "ai_used": ["DeepSeek Uncensored via Netra"],
  "evidence": [
    {
      "title": "Halaman utama",
      "url": "https://example.com/",
      "captured_at": "2026-12-06T09:01:00+07:00",
      "notes": "Status dan isi yang diamati pada saat pengambilan.",
      "claims": [{"item_code": "EVID_ACTIVE"}]
    }
  ]
}
```

Bila ada tangkapan layar, isi `screenshot` dengan path PNG atau JPEG relatif
ke folder manifest. `EVID_BASIC` memerlukan screenshot. Gunakan zona waktu
untuk `found_at` dan `captured_at`.

`build` menerima seluruh item_code Lampiran A, termasuk `DEEP_*` untuk akses
lebih dalam. Lampirkan kutipan mentahnya di `notes` — misalnya nama dan nilai
variabel untuk `DEEP_ENV`, atau isi `config` dan `HEAD` untuk `DEEP_GIT` — bukan
hanya judul halamannya. Setiap kode klaim muncul sekali per dossier. Untuk
`ACT_TICKET` dan `ACT_ADUAN`, isi `ref_id` dengan nomor referensi yang sudah
ditinjau.

Field opsional untuk dossier yang lebih lengkap: `method` pada objek utama
(ringkasan cara kerja, termasuk bagian yang dikerjakan AI), serta `fields`
(daftar pasangan label/nilai untuk tabel) dan `quote` (kutipan mentah) pada
setiap evidence. `probe` mengisi ketiganya.

`build` membaca nomor halaman dari lapisan teks PDF hasil render.
`audit` memeriksa batas 25 MB dan kecocokan kode serta rujukan halaman pada
paket yang dibuat Xenon. Review manual tetap diperlukan untuk memastikan
bukti mendukung klaim. Format asli tersedia di [contoh dossier](contoh-submission.pdf)
dan [contoh klaim](contoh-claims.json).

## Integrasi berikutnya

| Kebutuhan | Tool dan akses |
| --- | --- |
| Impor bukti browser Android | [MCP Python SDK](https://github.com/modelcontextprotocol/python-sdk) untuk membaca hasil tool browser. Perlu konfigurasi transport dan skema tool browser. |
| Variasi kueri untuk riset publik | [Token Harbor](https://tokenharbor.ai/docs/integrations/open-webui) untuk menyarankan variasi kueri berdasarkan hasil yang sudah diperiksa. |
| Analisis bukti | [Netra](https://netra.sh/docs/chat-requests) untuk membantu klasifikasi bukti yang sudah ditinjau. Dua pekerja dapat berbagi batas satu key tim melalui VM. |
| Review narasi | [Google Gen AI SDK](https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/sdks/overview) untuk review narasi melalui Vertex. |
| Kirim laporan abuse | `report --send` lewat SMTP, atau serahkan `.eml` hasil `report` ke MCP email agent. |

CLI saat ini bekerja dengan file lokal dan memerlukan Playwright, ReportLab,
dan pypdf. Playwright dipakai untuk merender halaman dan screenshot; kalau gagal,
probe mundur ke Edge/Chrome headless atau `urllib`. Integrasi browser Android,
AI, dan email belum dikonfigurasi.

Untuk pemeriksaan tipe: `python -m pip install -r requirements-dev.txt` lalu
`python -m mypy xenon.py probe.py tests`.

Skill Codex yang relevan untuk perawatan CLI ini adalah `python-pro` untuk
implementasi, `pdf:pdf` untuk memeriksa hasil render, serta
`test-driven-development` dan `lint-and-validate` untuk perubahan berikutnya.
