# Xenon

CLI Python untuk Hackathon 303: mengambil bukti publik dari satu seed domain,
menyusun dossier, dan mengaudit rujukan halamannya. `probe` mengisi manifest,
`build` merender `dossier.pdf` dan `claims.json`, `audit` memeriksa paket.

## Jalankan di VM

Gunakan Python 3.12 atau lebih baru. Contoh ini memakai shell Linux.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r requirements.txt
mkdir -p local
python xenon.py probe contoh.xyz out/contoh \
  --team Xenon --ai-used "DeepSeek Uncensored via Netra"
python xenon.py audit out/contoh/submission
python xenon.py build local/manifest.json out/submission-01
python -m unittest discover -s tests -v
```

Simpan manifest sebelum menjalankan `build`. Pilih satu folder output baru
untuk setiap paket. `local/` dan `out/` diabaikan Git.

## Probe

`probe` mengambil `https://<domain>/` (mundur ke HTTP bila TLS gagal), membaca
respons, lalu menulis `manifest.json`, salinan mentah di `raw/`, tangkapan layar
di `screens/`, dan langsung menjalankan `build` ke `<output>/submission/`.
Tidak ada permintaan yang mengubah situs target.

```sh
python xenon.py probe contoh.xyz out/contoh --timeout 8 --max-mirrors 8
```

Yang dikumpulkan bila tersedia dan lolos pemeriksaan tanda tangan:

- header aktif, IP, ASN (RIPE Stat), NS/TXT (DoH), RDAP, dan SAN sertifikat
- kata kunci judi beserta cuplikan konteksnya
- link alternatif/mirror yang diambil ulang, dengan sinyal favicon (mmh3),
  pelacak, judul, atau pola nama; hanya mirror bersinyal yang dicatat
- rekening bank, e-wallet, QRIS/NMID, dan prefix VA pada halaman deposit
- ad network, ID pelacak (GA/GTM/AdSense/Meta/TikTok), rantai redirect, APK
- path terbuka: `.git`, `.env`, directory listing, sourcemap, log,
  phpMyAdmin/Adminer, dump `.sql`/`.zip`
- klaim legal/18+ dan tangkapan layar homepage serta halaman deposit

Batasnya: tidak ada eksekusi JavaScript untuk isi dinamis (screenshot tetap
memakai browser headless bila tersedia), tidak login, tidak melewati CAPTCHA,
dan satu kali pengambilan tidak menangkap rotasi domain. Semua klaim hasil
probe tetap wajib ditinjau manual; `EVID_BASIC` hanya diklaim bila screenshot
benar-benar terbentuk.

Flag lain: `--no-screenshot`, `--no-enrich` (tanpa DNS/RDAP/TLS), `--insecure`
(paksa abaikan verifikasi sertifikat; sertifikat lemah juga diulang otomatis),
`--max-hops`, `--base-url`, `--no-build`, `--category`, `--submission-id`,
`--contact`.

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
| Review melalui email | Gmail di Codex dapat membantu membuka paket untuk review. Pengiriman dari VM memerlukan akses email terpisah. |

CLI saat ini bekerja dengan file lokal dan memerlukan dua dependensi,
ReportLab dan pypdf. Screenshot memakai Edge/Chrome/Chromium headless bila
tersedia. Integrasi browser Android, AI, dan email belum dikonfigurasi.

Untuk pemeriksaan tipe: `python -m pip install -r requirements-dev.txt` lalu
`python -m mypy xenon.py probe.py tests`.

Skill Codex yang relevan untuk perawatan CLI ini adalah `python-pro` untuk
implementasi, `pdf:pdf` untuk memeriksa hasil render, serta
`test-driven-development` dan `lint-and-validate` untuk perubahan berikutnya.
