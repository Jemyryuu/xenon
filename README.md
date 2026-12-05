# Xenon

CLI Python untuk membuat dossier Hackathon 303 dari bukti publik yang sudah
ditinjau. Satu manifest menghasilkan `dossier.pdf` dan `claims.json`.

## Jalankan di VM

Gunakan Python 3.12 atau lebih baru. Contoh ini memakai shell Linux.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r requirements.txt
mkdir -p local
python xenon.py build local/manifest.json out/submission-01
python xenon.py audit out/submission-01
python -m unittest discover -s tests -v
```

Simpan manifest sebelum menjalankan `build`. Pilih satu folder output baru
untuk setiap paket. `local/` dan `out/` diabaikan Git.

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
untuk `found_at` dan `captured_at`. Setiap kode klaim muncul sekali per
dossier. Untuk `ACT_TICKET` dan `ACT_ADUAN`, isi `ref_id` dengan nomor
referensi yang sudah ditinjau.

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
ReportLab dan pypdf. Integrasi browser, AI, dan email belum dikonfigurasi.

Skill Codex yang relevan untuk perawatan CLI ini adalah `python-pro` untuk
implementasi, `pdf:pdf` untuk memeriksa hasil render, serta
`test-driven-development` dan `lint-and-validate` untuk perubahan berikutnya.
