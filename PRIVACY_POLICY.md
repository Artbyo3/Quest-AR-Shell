# Privacy Policy — Horizon Spatial Client

**Effective Date:** December 13, 2026

Horizon Spatial Client ("the App") is a local PC-to-Quest mixed reality spatial companion application. We do not collect, store, sell, or transmit your personal data to external servers.

## Data Processed Strictly On-Device & Local LAN
All sensor, spatial, and media data accessed by the App remains strictly on your headset and on your private local network (USB or home Wi-Fi LAN) between the headset and the Windows PC companion you choose to pair with:

- **Mixed Reality Scene & Spatial Anchors (`USE_SCENE`, `USE_ANCHOR_API`):** Room surfaces, furniture bounds, and local spatial anchors are used to place virtual monitors, 3D objects, physics colliders, and occlusion meshes accurately in your room. Local anchor records are stored solely in private app storage on the headset and never leave your LAN.
- **Hand, Controller, Body, Eye, Face & Tracked Keyboard Input (`HAND_TRACKING`, `BODY_TRACKING`, `EYE_TRACKING`, `FACE_TRACKING`, `TRACKED_KEYBOARD`):** Tracking poses are used strictly in real time for direct interaction with your spatial panels, 3D scenes, and paired PC applications.
- **Microphone (`RECORD_AUDIO`):** Microphone audio is processed only when you explicitly activate the built-in local Mic Loop diagnostic or enable PC microphone forwarding to your paired PC. Audio is never recorded to disk by the App or uploaded externally.
- **Headset Camera (`HEADSET_CAMERA`):** Used only when you explicitly test camera hardware or enable PC-local computer vision / camera snapshots to your paired PC.
- **Local Network Discovery (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`):** Used solely to auto-discover (`UDP 8766`) and communicate (`HTTP/WebSocket 8765`) with your local PC companion over Wi-Fi or USB.

## Third-Party Sharing & Data Retention
We do not use analytics SDKs, advertising networks, telemetry servers, or cloud storage. Uninstalling the App removes all locally cached assets and saved connection preferences (`quest_shell_prefs` and local anchor metadata).

## Contact
For privacy or support inquiries regarding Horizon Spatial Client, contact the developer through the application's official distribution listing.
