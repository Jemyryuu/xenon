# Skrip VM

Dua jalur Android, pilih salah satu:

- **Redroid** (`redroid.sh`) — Android di Docker, tanpa KVM/nested virtualization.
  VM e2-standard bisa, jauh lebih murah. Rekomendasi default.
- **Emulator** (`android_setup.sh` + `emulators.sh`) — Android emulator penuh,
  butuh `/dev/kvm` dan mesin GCP dengan `--enable-nested-virtualization`.

Keduanya berakhir sama: browser kustom jalan di Android, DevTools-nya
di-forward ke `http://127.0.0.1:9223` dan `:9224`, lalu Xenon probe memakai
`--cdp-url` itu.

## Redroid (hemat)

```sh
chmod +x scripts/*.sh
scripts/redroid.sh setup     # docker + adb + modul binder + image
scripts/redroid.sh start     # redroid1 :5555, redroid2 :5556
# pasang/buka browser kustom
adb -s 127.0.0.1:5555 install -r browser.apk
adb -s 127.0.0.1:5555 shell am start -n <paket>/<activity>
adb -s 127.0.0.1:5556 install -r browser.apk
adb -s 127.0.0.1:5556 shell am start -n <paket>/<activity>
scripts/redroid.sh forward   # DevTools -> 9223 dan 9224
scripts/redroid.sh status
scripts/probe_pair.sh seed1.xyz seed2.xyz
scripts/redroid.sh stop
```

## Emulator (kalau sudah punya nested virt)

```sh
scripts/android_setup.sh
scripts/emulators.sh start
# buka browser kustom di emulator-5554 & emulator-5556
scripts/emulators.sh forward
scripts/probe_pair.sh seed1.xyz seed2.xyz
scripts/emulators.sh stop
```

## Variabel yang bisa dioverride

| Variabel | Default | Arti |
| --- | --- | --- |
| `IMAGE` | `redroid/redroid:14.0.0-latest` | image redroid |
| `NAME1`, `NAME2` | `redroid1`, `redroid2` | nama container |
| `AVD1`, `AVD2` | `xenon1`, `xenon2` | nama AVD (jalur emulator) |
| `PORT1`, `PORT2` | `5555`, `5556` | adb/emulator port |
| `CDP1`, `CDP2` | `9223`, `9224` | port DevTools host |
| `SOCKET1`, `SOCKET2` | auto | nama socket `localabstract` browser kustom |
| `MEM1`, `MEM2`, `CPU1`, `CPU2` | `3072m`, `2` | batas resource per container |
| `DATA_DIR` | `$HOME/redroid` | data container |
| `GPU_MODE` | `guest` | render software redroid |
| `OUT_ROOT` | `out` | folder output probe |
| `WAIT_MS` | `3000` | jeda tunggu JS saat render |

## Catatan

- Redroid butuh modul kernel `binder_linux`. Kalau `modprobe` gagal, pasang
  `linux-modules-extra-$(uname -r)` lalu ulangi `setup`, atau pakai Ubuntu
  22.04. Redroid x86_64 saja, jadi APK browser kustom harus punya lib x86_64.
- Emulator butuh nested virtualization. Tanpa `/dev/kvm`, jangan dipakai.
- Kalau Playwright tidak bisa membuat tab baru di browser mobile kustom,
  jalankan probe dengan `--no-browser` dan ambil screenshot lewat MCP/browser.
- Dua instance + dua probe: redroid nyaman di 4 vCPU/16 GB, emulator butuh
  8 vCPU/32 GB.
