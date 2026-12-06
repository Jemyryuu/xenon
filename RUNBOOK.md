# Runbook: VM GCP + Android + Xenon + Cinder

Urutan dari nol sampai paket submission jadi. Ganti `slot-satu.xyz` dll dengan
target kalian.

## 0. Buat VM (nested virtualization wajib untuk emulator)

```sh
gcloud compute instances create xenon-vm \
  --zone=asia-southeast2-a \
  --machine-type=n2d-standard-8 \
  --image-family=ubuntu-2404-lts-amd64 --image-project=ubuntu-os-cloud \
  --boot-disk-size=80GB --boot-disk-type=pd-balanced \
  --maintenance-policy=TERMINATE \
  --enable-nested-virtualization

gcloud compute ssh xenon-vm --zone=asia-southeast2-a --tunnel-through-iap
```

Cek akselerasi (dua-duanya harus keluar):

```sh
ls -l /dev/kvm
grep -cE 'vmx|svm' /proc/cpuinfo
```

Kalau `n2d` tidak tersedia di zona itu, ganti ke `n2-standard-8` (sedikit lebih
mahal). Minimal praktis 8 vCPU / 32 GB untuk dua emulator + dua probe. Untuk
versi paling murah, lihat bagian "Opsi paling murah" di bawah.

## Opsi paling murah

| Konfigurasi | vCPU/RAM | Cocok untuk | Relatif |
| --- | --- | --- | --- |
| `n2d-standard-4` + 1 emulator | 4/16 | probe berurutan, paling murah | termurah |
| `n2d-standard-8` | 8/32 | 2 emulator paralel, stabil | murah |
| `n2d-standard-8` + SPOT | 8/32 | 2 paralel, bisa di-preempt | termurah untuk 2 paralel |
| `n2-standard-8` | 8/32 | cadangan kalau n2d tidak ada | lebih mahal |
| `e2-*` | apa pun | **tidak bisa**: E2 tidak mendukung nested virtualization | — |

Spot (hemat 60–70%, tapi bisa dimatikan GCP sewaktu-waktu):

```sh
gcloud compute instances create xenon-vm \
  --zone=asia-southeast2-a \
  --machine-type=n2d-standard-8 \
  --provisioning-model=SPOT --instance-termination-action=STOP \
  --image-family=ubuntu-2404-lts-amd64 --image-project=ubuntu-os-cloud \
  --boot-disk-size=80GB --boot-disk-type=pd-balanced \
  --maintenance-policy=TERMINATE \
  --enable-nested-virtualization
```

Kalau kena preempt, VM berhenti tapi disk tetap ada; start lagi, emulator
di-boot ulang, dan `out/` tidak hilang. Paling murah absolut: `n2d-standard-4`
(tanpa spot) + **satu** emulator, probe berurutan:

```sh
emulator -avd xenon1 -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -accel on -cores 2 -memory 3072 -port 5554 &
adb -s emulator-5554 wait-for-device

python xenon.py probe seed1.xyz out/seed1 \
  --cinder-url http://127.0.0.1:8789/mcp --wait-ms 3000
python xenon.py probe seed2.xyz out/seed2 \
  --cinder-url http://127.0.0.1:8789/mcp --wait-ms 3000
```

Disk juga bisa ditekan: `--boot-disk-size=60GB --boot-disk-type=pd-standard`
(SDK + 2 AVD + output biasanya masih muat; performa emulator sedikit turun).

## 1. Dasar + Xenon

```sh
sudo apt-get update && sudo apt-get install -y python3-venv git
git clone <repo> ~/xenon && cd ~/xenon
python3 -m venv .venv && . .venv/bin/activate
python -m pip install -r requirements.txt
python -m unittest discover -s tests        # opsional, 37 test
```

## 2. API key

```sh
cp .env.example .env
nano .env
```

Isi yang perlu:

```
NETRA_API_KEY=...        # dari dashboard imphnen (DeepSeek Uncensored)
SHODAN_API_KEY=...       # opsional
CENSYS_API_TOKEN=...     # opsional
URLSCAN_API_KEY=...      # opsional
XENON_SMTP_HOST=...      # opsional, untuk report --send / send
XENON_SMTP_PORT=587
XENON_SMTP_USER=...
XENON_SMTP_PASSWORD=...
XENON_SMTP_FROM=...
XENON_SMTP_SSL=false
```

```sh
chmod 600 .env
python xenon.py keys                      # cek [OK]/[--]
python xenon.py keys --smtp-example       # template smtp.json
```

Alternatif tanpa `.env`:

```sh
export NETRA_API_KEY="isi-key"            # Linux
$env:NETRA_API_KEY = "isi-key"            # Windows PowerShell (kalau lokal)
```

## 3. Android SDK + dua AVD

```sh
chmod +x scripts/*.sh
scripts/android_setup.sh
```

Selesai berarti ada AVD `xenon1` dan `xenon2`.

## 4. Nyalakan dua emulator

```sh
scripts/emulators.sh start
adb devices -l
```

Kalau gagal boot, cek `$HOME/emulator-logs/emulator-*.log`. Pastikan
`/dev/kvm` ada.

## 5. Pasang & buka Cinder + sambungkan

```sh
adb -s emulator-5554 install -r cinder-mcp-browser-v0.9.0-debug.apk
adb -s emulator-5554 shell am start -n dev.cinder.browser.mcp/dev.cinder.browser.MainActivity
adb -s emulator-5556 install -r cinder-mcp-browser-v0.9.0-debug.apk
adb -s emulator-5556 shell am start -n dev.cinder.browser.mcp/dev.cinder.browser.MainActivity
```

Sambungkan port DevTools dan MCP Cinder ke host:

```sh
scripts/emulators.sh forward
# emulator-5554 -> 9223 (CDP) dan 8789 (Cinder MCP)
# emulator-5556 -> 9224 (CDP) dan 8790 (Cinder MCP)

curl -s http://127.0.0.1:8789/health
curl -s http://127.0.0.1:9223/json/version
```

Kalau di Cinder "Require auth" nyala, ambil token dari dialog MCP-nya lalu:

```sh
export CINDER_TOKEN="<token>"
```

## 6. Probe

Cinder (DOM + screenshot lewat MCP):

```sh
python xenon.py probe slot-satu.xyz out/slot-satu.xyz \
  --cinder-url http://127.0.0.1:8789/mcp --cinder-token "$CINDER_TOKEN" \
  --team Xenon --ai-used "DeepSeek Uncensored via Netra" \
  --enum --wait-ms 3000
```

CDP/Playwright (fallback kalau Cinder tidak dipakai):

```sh
python xenon.py probe slot-satu.xyz out/slot-satu.xyz \
  --cdp-url http://127.0.0.1:9223 --mobile \
  --team Xenon --ai-used "DeepSeek Uncensored via Netra" \
  --enum --wait-ms 3000
```

Dua probe paralel, dua emulator:

```sh
# backend Cinder
BACKEND=cinder scripts/probe_pair.sh slot-satu.xyz slot-dua.xyz

# backend CDP
scripts/probe_pair.sh slot-satu.xyz slot-dua.xyz
```

Uji tulis DEEP_WRITE (hanya kalau diperbolehkan): tambahkan `--write`.

Audit mandiri:

```sh
python xenon.py audit out/slot-satu.xyz/submission
```

## 7. Analisis, laporan, tindakan, kirim

```sh
python xenon.py ai out/slot-satu.xyz
# kalau Netra sibuk, jalankan beberapa paket berurutan:
python xenon.py ai out/slot-satu.xyz out/slot-dua.xyz --gap 30 --retries 8 --retry-wait 10
python xenon.py ai out/slot-satu.xyz --dry-run     # lihat prompt tanpa memanggil API

python xenon.py report out/slot-satu.xyz --contact ketua@tim.id
python xenon.py report out/slot-satu.xyz --target registrar --send --smtp smtp.json
python xenon.py report out/slot-satu.xyz \
  --record ACT_TICKET=HS-2291-XYZ --build out/slot-satu.xyz/submission-act

python xenon.py track out/slot-satu.xyz --block-dns 180.131.144.144 \
  --build out/slot-satu.xyz/submission-final

python xenon.py send out/slot-satu.xyz/submission-final --to panitia@alamat.tld --zip
```

## 8. Ambil hasil

```sh
gcloud compute scp --recurse xenon-vm:~/xenon/out/slot-satu.xyz ./hasil/ \
  --zone=asia-southeast2-a --tunnel-through-iap
```

Dua berkas final ada di `out/slot-satu.xyz/submission-final/`: `dossier.pdf`
dan `claims.json`.

## 9. Hardening + teardown

```sh
sudo ufw default deny incoming
sudo ufw default allow outgoing
sudo ufw allow OpenSSH
sudo ufw enable

ss -lntp | grep -E ':(5554|5556|9223|9224|8789|8790)' || echo 'aman (localhost saja)'
```

Jangan buka port adb/CDP/MCP ke internet. Hapus VM setelah selesai:

```sh
gcloud compute instances delete xenon-vm --zone=asia-southeast2-a
```

## Override yang sering dipakai

| Variabel | Default |
| --- | --- |
| `AVD1`, `AVD2` | `xenon1`, `xenon2` |
| `PORT1`, `PORT2` | `5554`, `5556` |
| `CDP1`, `CDP2` | `9223`, `9224` |
| `MCP1`, `MCP2` | `8789`, `8790` |
| `BACKEND` | `cdp` (`cinder` untuk MCP) |
| `CINDER1`, `CINDER2`, `CINDER_TOKEN` | `http://127.0.0.1:8789/mcp`, `:8790/mcp`, kosong |
| `OUT_ROOT`, `WAIT_MS` | `out`, `3000` |
| `SHODAN_API_KEY`, `CENSYS_API_TOKEN` | kosong |
