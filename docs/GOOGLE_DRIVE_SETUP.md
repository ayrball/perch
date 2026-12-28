# ☁️ Google Drive Cloud Backup Setup Guide for Perch

Perch uploads completed video segments to a `Perch Recordings` folder in your Google Drive using the **Google Drive API v3** and **WorkManager**. It only requests the `drive.file` scope, so it can see just the files and folders it created.

Follow these steps once per Google Cloud project, then connect from the app.

---

## 1. Create a Google Cloud Project
1. Open the [Google Cloud Console](https://console.cloud.google.com/).
2. **Select a project → New Project**, name it `Perch Security Camera`, **Create**.

## 2. Enable Google Drive API
**APIs & Services → Library →** search **Google Drive API → Enable**.

## 3. Configure the OAuth consent screen
1. **APIs & Services → OAuth consent screen**, user type **External**, **Create**.
2. App name `Perch`, plus your email as support and developer contact.
3. **Scopes → Add or remove scopes →** `.../auth/drive.file`.
4. Add the Google account(s) you will back up from under **Test users**. While the app is in *Testing* mode, only listed test users can sign in, and Google may expire their grants periodically (see *Troubleshooting*).

## 4. Create the Android OAuth client
1. **APIs & Services → Credentials → Create credentials → OAuth client ID**, type **Android**.
2. Package name `com.perch.cam`.
3. SHA-1 fingerprint of the key that signs your build. For a debug build:
   ```powershell
   keytool -list -v -keystore "$env:USERPROFILE\.android\debug.keystore" -alias androiddebugkey -storepass android -keypass android
   ```
4. **Create**. No client ID needs to be pasted into the app: Android matches package name + signature.

---

## 5. Connect from the app
On the camera phone: **Settings → Connect Google Drive**

1. Pick your Google account.
2. Approve the Drive access prompt.
3. Perch makes a real Drive call to confirm it works. Only then does it show your account and real storage usage. If anything fails you get the reason right on the screen and nothing is marked as connected.

Backups then run automatically: right after each clip is saved, and every 15/30/60 minutes as a safety net. **Only on Wi-Fi** (default) holds uploads until you're on an unmetered network.
Android decides which connections count as unmetered. Perch checks again when queued work starts and between upload parts.
If you change networks, a part already in transit can still finish. A later backup can restart an interrupted file.

## 6. What happens to the files

- Each saved clip is uploaded to **Perch Recordings** in your Drive with the camera's name and the time.
- **Drive clean-up**: Perch deletes its own clips after 14 days, and the oldest ones when they take more than 10 GB in total. Change both in Settings, or choose *Never* and *No limit*. The limits count the clips of **all cameras** on the same Google account, and the strictest camera wins. Deleted clips do **not** go to Drive's trash, because files there still use space. Perch cannot see or delete any other file. Clips uploaded by versions from before this feature are never deleted, and those installs start with both limits off.
- If Drive is full, Perch only considers files already due for removal under your limits. Perch protects shared and starred files and files less than one hour old. If eligible files cannot free enough space, uploads pause.
- Version 2 verifies uploads and remembers incomplete attempts. It also offers [optional backup encryption](BACKUP_PROTECTION.md). Save and test the recovery code before relying on encrypted backups.
- **Space on the phone is capped** (Settings → Space for clips, default 8 GB). The oldest clips that are already in Drive go first, then the oldest others. Viewers open a clip that is only in Drive through a link.

## Troubleshooting

| What you see | What it means |
|--------------|---------------|
| Notification *Google Drive needs you to sign in* and **Sign in again** | Google revoked or expired the grant. Tap **Sign in again** in Settings. Uploads pause (nothing is lost) until you do. Apps left in *Testing* mode can have grants expire after a few days: moving the consent screen to *In production* avoids that. |
| *Google rejected the sign-in* when connecting | The OAuth client doesn't match this build: check the package name and the SHA-1 of the key actually used to sign it (debug vs release). |
| Notification *Google Drive is full* | Backups pause until you free space. Local retention keeps the phone from filling in the meantime. |
| Uploads stay pending | Check Only on Wi-Fi, that the phone has internet. |
