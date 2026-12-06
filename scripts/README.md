# Skrip VM

Dua emulator Android headless + dua probe Xenon paralel, dalam satu VM.

```sh
chmod +x scripts/*.sh
scripts/android_setup.sh      # SDK Android + AVD xenon1/xenon2
scripts/emulators.sh start    # dua emulator headless + tunggu boot

# pasang/buka browser kustom di tiap emulator
adb -s emulator-5554 install -r browser.apk
adb -s emulator-5554 shell am start -n <paket>/<activity>
adb -s emulator-5556 install -r browser.apk
adb -s emulator-5556 shell am start -n <paket>/<activity>

scripts/emulators.sh forward  # DevTools -> http://127.0.0.1:9223/:9224
                              # + Cinder MCP -> http://127.0.0.1:8789/:8790/mcp
scripts/emulators.sh status
scripts/probe_pair.sh seed1.xyz seed2.xyz                 # backend CDP
BACKEND=cinder scripts/probe_pair.sh seed1.xyz seed2.xyz  # backend Cinder MCP
scripts/emulators.sh stop
```

## Variabel yang bisa dioverride

| Variabel | Default | Arti |
| --- | --- | --- |
| `AVD1`, `AVD2` | `xenon1`, `xenon2` | nama AVD |
| `PORT1`, `PORT2` | `5554`, `5556` | port emulator |
| `CDP1`, `CDP2` | `9223`, `9224` | port DevTools host |
| `MCP1`, `MCP2` | `8789`, `8790` | port Cinder MCP host (forward ke 8789 device) |
| `BACKEND` | `cdp` | `cdp` atau `cinder` (probe_pair) |
| `CINDER1`, `CINDER2`, `CINDER_TOKEN` | `http://127.0.0.1:8789/mcp` dst | endpoint Cinder |
| `SOCKET1`, `SOCKET2` | auto | nama socket `localabstract` browser kustom |
| `ACCEL` | `auto` | `on`/`off`; otomatis lihat `/dev/kvm` |
| `EMU_CORES`, `EMU_MEMORY` | `2`, `3072` | core & RAM per emulator (MB) |
| `SYSTEM_IMAGE` | `system-images;android-34;google_apis;x86_64` | image emulator |
| `OUT_ROOT` | `out` | folder output probe |
| `WAIT_MS` | `3000` | jeda tunggu JS saat render |

## Catatan

- Nested virtualization wajib (`--enable-nested-virtualization` + `/dev/kvm`).
  Tanpa itu emulator jalan sangat lambat atau gagal boot.
- Dua emulator + dua probe butuh minimal 8 vCPU / 32 GB.
- Kalau nama socket DevTools browser kustom bukan `*devtools_remote*`, cari
  dengan `adb -s emulator-5554 shell cat /proc/net/unix | grep -i devtools`,
  lalu set `SOCKET1`/`SOCKET2`.
- Kalau Playwright tidak bisa membuat tab baru di browser mobile kustom,
  jalankan probe dengan `--no-browser` dan ambil screenshot lewat MCP/browser;
  probe tetap menggabungkan HTML/text/screenshot yang tersedia.
- Jangan buka port emulator/adb/CDP ke internet.
