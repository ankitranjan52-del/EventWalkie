# EventWalkie — Offline Zero-Hardware Android Walkie-Talkie

## How to Build the Installable APK on GitHub (No Android Studio Required)
1. Create a new repository on **GitHub** (e.g., `EventWalkie`).
2. Unzip `EventWalkie-Android-Project.zip` and upload all files (including the hidden `.github` folder!) to your GitHub repository.
3. Click the **Actions** tab in your GitHub repository.
4. Click **Build EventWalkie APK** -> wait ~2–3 minutes for the green checkmark.
5. Scroll down to **Artifacts** and download **EventWalkie-Debug-APK** (`app-debug.apk`).

## How to Test on 2 Android Phones (Completely Offline)
1. Install `app-debug.apk` on both phones and accept all permissions.
2. Tap **Enable Unrestricted Battery** on both phones so Android doesn't kill the app when locked.
3. Turn on **Airplane Mode**, then turn **Wi-Fi** and **Bluetooth** back ON.
4. Tap **START SHIFT** on both phones.
5. On Phone 1, tap **LOCAL HUB** — it displays a temporary offline Wi-Fi name and password.
6. Connect Phone 2 to that offline Wi-Fi network.
7. Press and hold **HOLD TO TALK** on either phone for instant, zero-internet push-to-talk audio, or tap **SOS STROBE** to test emergency alerts over both Wi-Fi and BLE Mesh.
