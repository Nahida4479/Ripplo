# Ripplo

🇬🇧 English | [🇵🇱 Polski](README.pl.md)

<p align="center"><img src="./public/Ripplo animated banner .gif"></p>

<p align="center" style="text-align: center; font-weight: bold;">An end-to-end encrypted mesh messenger that works offline. No servers, no accounts, no internet, messages hop from phone to phone over Bluetooth, Wi-Fi or LoRa radios.</p>

<div align="center">
<img src="https://img.shields.io/badge/Ripplo-Offline_Mesh_Messenger-blue">
<img src="https://img.shields.io/badge/Android-3DDC84?logo=android&logoColor=white" alt="Android">
<img src="https://img.shields.io/badge/iOS-000000?logo=apple&logoColor=white" alt="iOS">
<img src="https://img.shields.io/badge/Flutter-3.50-02569B?logo=flutter&logoColor=white" alt="Flutter 3.50">
<img src="https://img.shields.io/badge/libsignal-PQXDH-3A76F0?logo=signal&logoColor=white" alt="libsignal PQXDH">
<a href="./LICENSE"><img src="https://img.shields.io/github/license/Nahida4479/Ripplo"></a>
<img src="https://github.com/Nahida4479/Ripplo/actions/workflows/build.yml/badge.svg">
</div>

# Features

- **No servers, no accounts, no phone numbers, no internet connection needed.**
- Phones form a mesh, every phone in range can relay messages for others.
- End-to-end encryption with Signal's official `libsignal` library for chats, groups, voice notes, calls, photos and videos. Post-quantum protection: PQXDH (X25519 + Kyber-1024 / ML-KEM) key exchange.
- Those relaying a packet cannot see who wrote the message.
- Encrypted local database, with the key held in the Android Keystore.
- Several transports at once (BLE, Bluetooth, LAN, Wi-Fi Direct, Wi-Fi Aware, LoRa). The fastest working link is always used.
- Add friends with a QR code, an invite link (no server involved) or in the Find people tab.
- Key verification: compare QR codes in person or confirm manually.
- Relaying works with the screen off.
- Photos and videos (up to 20 MB).
- A variety of app themes.
- Checksum verification during updates.
- Polish and English languages.

<img src="./public/Screen/en/chat.png" width="200px">

# How to use?
1. [Install Ripplo](#install).
2. Enter a username. The keys are generated on the phone and never leave it.
3. Grant the permissions and, on Android, allow background relaying.
4. Add a friend: open the QR icon in the **Chats** tab and scan their code, paste an invite link, or pick them in the **Find people** tab.
5. [Verify the key](#verifying-a-contact) of the person you added, or wait for automatic verification (if you are nearby).
6. Write a message. If your friend is out of direct range, other Ripplo phones between you will relay it (if there are any).

# How it works

## Transports

Every transport carries the same byte stream, so one person can be reachable over several links at the same time (for example Bluetooth Low Energy and Wi-Fi Direct). The app measures the speed of each link and sends the encrypted packets through the fastest and most stable working link.

| Medium | Android |
|---|---|
| BLE (GATT) | yes |
| Bluetooth L2CAP (BLE CoC) | yes (Android 10+) |
| Bluetooth Long Range | yes |
| LAN | yes |
| Wi-Fi Direct | yes |
| Wi-Fi Aware | yes |
| Apple Multipeer | no |
| LoRa radio | An additional device is required |

## LoRa radio

Ripplo supports LoRa radios running Meshtastic firmware. If the person you want to send a message to is far away, the message can be relayed through the LoRa network, and then onward by mesh devices in the area where the message was received.

> [!WARNING]
> Due to the limitations of the LoRa radio, only text messages can be relayed through it.

## Encryption

- **The Signal protocol**, via the `libsignal` library, with post-quantum protection.
- The sender's identity is wrapped in an extra layer that only the recipient can open, so the phones relaying a packet do not learn who is talking to whom.
- **Attachments** (voice notes, photos, videos) are encrypted once with a random key, then split into 32 KiB chunks and sent separately. The key is sent in a message encrypted with the **Signal** protocol.
- **Voice calls**: the call key is generated randomly at the start and passed to the other side in a message encrypted with the **Signal** protocol. The audio is encrypted with AES-256-GCM, and the key is deleted when the call ends.

> [!NOTE]
> Devices relaying packets cannot see who you are talking to or what you are sending to another person.

## Adding friends

- **QR code**: scan the code shown in **My code**.
- **Invite link**: `ripplo://add/...` contains your name and public keys.
- **"People nearby" tab**: asks the mesh who is nearby. The **People nearby** tab can return at most 20 people (a safeguard against overloading the network). 

<img src="./public/Screen/en/add-contact.png" width="200px">

## Verifying a contact (checking that the public key has not been swapped)

| Level | Meaning |
|---|---|
| Nearby | The key is verified over a direct link; the key's owner must be physically in range of the other person. |
| QR | Scanning the QR code in person. |
| Manual | Manually marking that the contact is who they claim to be. |

<img src="./public/Screen/en/request.png" width="350px">

## How messages travel

- Every phone passes a packet on to its neighbors, and the route is remembered.
- There is no hop limit: a message crosses any chain of phones, however long.
- Messages cannot loop: every phone forwards a given packet at most once, and duplicates are dropped without being forwarded.
- If every path fails, the sender sees **"Out of range"**.
- Relaying happens in the background without any user action.

> [!NOTE]
> Relayed messages are never shown and never trigger a notification.

## App limits

- Text: 1000 characters.
- Attachments: 20 MB (before encryption), sent in chunks.
- Speed: 200 packets/s and 32 MiB queued per link; overflow is dropped.


# Install

## Android

Download `Ripplo-vX.Y.Z.apk` from [Releases](https://github.com/Nahida4479/Ripplo/releases). Or from the [official website](https://ripplo.nahida4479.org/).

<!-- ## IOS

The release contains an **unsigned** IPA file (`Ripplo-vX.Y.Z-beta-unsigned-for_developers.ipa`). It has to be signed using [SideStore](https://sidestore.io/). -->

# Contributors

<a href="https://github.com/Nahida4479/Ripplo/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=Nahida4479/Ripplo" alt="Contributors">
</a>

# License
Released under the [GNU Affero General Public License v3.0](./LICENSE) (AGPL-3.0-only) © 2026 [nahida4479](https://github.com/Nahida4479).
You may use, modify and share Ripplo, but anything you distribute or make available to others that is based on it must also be AGPL-3.0 with its source code available. Provided "as is", without warranty.
