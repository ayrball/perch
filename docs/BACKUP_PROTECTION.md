# Drive Backup Protection

Encryption starts off. Each camera has its own setting. The camera reads it before each upload attempt.
An upload already in progress can finish with the previous setting.
The setting does not change existing Drive files, local recordings, or live video.

## Enable Encryption

1. Open Settings on the camera phone.
2. Select **Generate Recovery Code**.
3. Save the complete 43-character code in a separate password manager.
4. Enter that code in **Recovery code**.
5. Select **Enable Encryption**.
6. Connect Drive if necessary.
7. Test recovery before you enable automatic deletion of local clips.

Anyone with the code and an encrypted file can read that recording.
Keep the code away from the backup folder. Clear the clipboard after copying it.
Perch cannot recover a lost code after you lose the phone or remove its saved key.

To reuse a code on a new camera, enter it and select **Use Existing Code** before connecting Drive.
To change codes, save the old code first. Select **Turn Off Encryption**, then confirm.
Pause uploads during this change to avoid sending plain MP4 files.
Keep each old code for its own backups.

## Recover an MP4

1. Open camera Settings on a phone with Perch.
2. Enter the original recovery code. Leave it blank only for the matching saved key.
3. Select **Recover MP4**.
4. Choose a `.perch` file from Drive or local storage.
5. Wait for verification. Then choose a private destination for the plain MP4.
6. Wait for **Recovered the MP4.** before opening the file.

Recovery works with encryption off. It needs no Perch Drive connection for a downloaded file.
Drive cannot preview encrypted clips. Use the Drive creation time to identify a clip.
The camera needs temporary space for one encrypted copy. Recovery also needs space for the output.
Beta 3 checks the entire encrypted copy before it opens the save picker.
A wrong code or incomplete backup does not create an MP4. Cancelling the picker releases the temporary copy.
If writing fails, Perch tries to empty the new local file through its original file handle.
A cloud provider may leave an empty or incomplete MP4. Check for partial output before retrying.
Keep Settings open during recovery. If Android restarts the screen, select the file again.

## Upload and Cleanup Rules

- Perch checks the original size against the recording index and checks the original contents again after upload.
- Perch compares the Drive ID, byte count and SHA-256 checksum with the actual upload.
  It requests file details once if Drive omits size or checksum.
  Only a verified upload earns `UPLOADED`. A failed check returns the recording to `PENDING`.
  Perch saves a reserved file ID before uploading. After a lost response, it checks that ID before retrying.
  Phone storage pressure can still remove pending clips.
- Limits apply across cameras in one private, owned **Perch Recordings** folder.
  Duplicate or shared folders block backup. Cleanup requires complete results and a camera tag.
  Perch skips starred, shared, moved and untagged files. It recognizes MP4 and tagged encrypted files.
  Perch counts the first hour toward the budget but protects those files from deletion.
  It checks the file version and eligibility again before permanent deletion.
  A concurrent change between that check and deletion remains possible.
- Only a storage quota error during upload can trigger emergency cleanup.
  Perch checks current usage, total capacity and the actual upload size.
  It selects the oldest files due under the age or projected size limit.
  It deletes only enough files to cover the shortage, then retries once.
  Missing quota data, insufficient eligible space or both limits off prevent emergency deletion.
  Rate limits do not authorize deletion. A single recording above the configured limit stays pending.
- This phone clears its local Drive link after its own confirmed deletion.
  A folder listing alone cannot confirm deletion. Links can become stale after another camera or person deletes files.

## File Format and Key Storage

Perch generates 32 random bytes and displays unpadded URL-safe Base64.
Android Keystore holds a separate AES key. Perch uses AES-GCM to wrap the recovery key in private no-backup storage.
A read or unwrap error stops upload. To replace a damaged key, pause uploads and re-enable with the saved code.
Drive sees file size, timing, random filename and private app metadata including the camera ID.

All integers use big-endian order. Version 1 uses these fields.

1. Eight ASCII bytes `PERCH001`, 32 random salt bytes and the original length as a positive 64-bit integer.
2. The file key is HMAC-SHA256 with the recovery key over the version bytes followed by the salt.
3. Each chunk contains up to 1,048,576 plaintext bytes encrypted with AES-256-GCM, followed by a 16-byte tag.
4. The 12-byte nonce contains four zero bytes and the 64-bit plaintext byte offset.
5. Each chunk authenticates the original eight length bytes as additional data. Reject missing or extra bytes.

## Checks

`BackupProtectionTest` uses synthetic data. It checks both upload formats, recovery across chunk boundaries,
incorrect codes, altered files, truncation, extra bytes, quota shortfalls and the first-hour protection.
The existing `DriveJanitorTest` covers the shared age and size rules.
Device checks should cover Keystore persistence across restart, picker cancellation, offline recovery on a second phone,
and a failed upload with automatic local deletion enabled.
