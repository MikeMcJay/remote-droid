# Remote Droid

Bringing Android Auto everywhere!

## What does it do?

Bridges Android Auto's Head Unit Server via the Android Auto Protocol (AAP) to native Android displays or any web browser—streaming live H.264 video, audio, multi-touch input, microphone audio, and vehicle sensor state (Parked/Driving, Night Mode, LHD/RHD).

![til](https://firebasestorage.googleapis.com/v0/b/mike-mc-jay.appspot.com/o/images%2Fprojects%2Fremote-droid%2Fread-me%2FScreen_recording_20261218_131027.gif?alt=media&token=249a0882-9ab7-4c55-8e26-41c4b9c15db4)

## Requirements & Prerequisites
- Android version: **Android 7.0+**
- On the host device running Android Auto:
    - Android Auto installed with Developer Mode enabled (Settings → tap Version 10 times → top-right menu → Developer settings → Start head unit server)
    - AAP Client Certificate configured in (Settings → Android Auto Head Unit Certificate)
- On a Receiver tablet without Android Auto: Only RemoteDroid is required - no Android Auto APK, Play Services, or .p12 certificate is needed on the tablet.

## AAP Client Certificate
In order to run the Android Auto Head Unit server, an AAP client .p12 or .pfx certificate needs to be passed. This is because the head unit requires mutual TLS with a certificate that is trusted by Google's Automotive trust anchor.

> Note: Remote Droid does not bundle, distribute, or provide .p12/.pfx certificates or private keys. You must provide your own authorized certificate (for example, from your own OEM/authorized head unit environment or Android Auto DHU testing setup — see [Google's Desktop Head Unit documentation](https://developer.android.com/training/cars/testing/dhu)

## Installation

1. Download the APK from the release page ([Latest release](https://github.com/MikeMcJay/remote-droid/releases/tag/latest))
2. Allow installing apps from unknown sources. Android will show a prompt to allow your browser to install apps. Tap **Settings** and enable **Allow from this source**.

## Streaming Modes

You have several ways of streaming Android Auto depending on the device you plan to use.
| Streaming Mode | What it does |
|----------|--------|
| On-Device Player | Decodes AA locally on the same phone/tablet. |
| Receiver (From Phone) | Pulls the stream natively from a phone running RemoteDroid (via local server or cloud relay) to your other device. |
| Local Server | Runs an on-device Ktor HTTPS/WSS (:8443), HTTP (:8080), and WebRTC server over Wi-Fi/hotspot (plus optional Local VPN DNS/TUN bridge). |
| Cloud Relay | Pushes the stream outbound over port 443 to your own self-hosted relay/ server (Node + Caddy) for networks/browsers that block private LAN IPs. |
| Hybrid WebRTC | Uses the Cloud Relay for discovery/signaling and upgrades to direct P2P WebRTC over hotspot when reachable, falling back to WebSocket relay automatically. |

## Quick Start Walkthroughs

| Streaming Mode | How to use it |
|----------|--------|
| Standalone On-Device Player | Start AA Head Unit Server → load .p12 → select On-Device Player → Start Streaming; press system Back in the player to bring up the floating HUD. |
| Phone → Tablet (Receiver Mode) | Enable hotspot/same Wi-Fi → start Local Server on the phone → choose Receiver (From Phone) on the tablet → tap the auto-discovered host or enter IP:8443 → Connect & Launch Player. |
| External Browser | Start Local Server or Cloud Relay, open the Dashboard URL or scan the QR code; note self-signed cert prompt on local HTTPS unless using a custom TLS .p12 or Cloud Relay. |
| Self-Hosted Relay | [Check here](https://github.com/MikeMcJay/remote-droid/tree/main/relay) for Docker/Caddy or Cloudflare Tunnel setup. |

## Audio Controls

Audio can be routed either towards the receiver device or played on the host device itself when in **Receiver** mode. If you are intending to use your car speakers to listen to audio, disable **Play streamed audio on this device** for the receiver device and connect your phone to your car via bluetooth.

## Parking vs Driving Toggle
You can disable or enable parking mode either in settings or in the display HUD with the toggle **Parked Mode**.
> Note: RemoteDroid is an experimental project for educational, development, and stationary testing purposes. The Parked (Unrestricted) sensor toggle bypasses Android Auto's motion and UI safety restrictions and must only be used while the vehicle is completely stationary and safely parked. Never view unrestricted content, video playback, or developer/configuration screens while driving. You are solely responsible for complying with all applicable traffic and distracted-driving laws in your jurisdiction; the author(s) assume no responsibility or liability for any injury, damage, or legal consequences resulting from the use or misuse of this software.