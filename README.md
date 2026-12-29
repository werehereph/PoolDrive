# PoolDrive

PoolDrive is an Android app that brings several cloud storage accounts together, so you can see your total free space and manage files in one place.

**Version:** 0.18
**Requires:** Android 8.0 or newer

## Supported storage

| Provider | Status |
|---|---|
| Google Drive | Supported |
| Koofr | Supported (uses an app password) |
| OneDrive | Supported |
| Dropbox | Supported |
| MEGA, Box, pCloud | Coming later |

## Features

### Storage overview
- Combined free and used space across accounts
- Accounts grouped by provider, with space shown for each
- Tap to reconnect an account; hold to remove it

### Files
- Upload photos, videos and other files, with the option to rename first
- Upload from other apps using Android's Share button
- Uploads continue in the background with progress shown
- Open, download, rename, move and delete
- Select several files to download at once
- Create public links, and turn them off again
- Upload date on each file (last-modified date for Koofr and Dropbox)
- Optional thumbnails (Google Drive and OneDrive)

### Folders
- Create, rename and delete folders and subfolders
- Folders organize your view across all accounts

### Sync
- Sign in with a main Google account to restore your account list and folders on another phone
- Other Google accounts must also be added to that phone

### Settings and security
- Light theme (default) or dark theme
- Optional app password
- Biometric unlock (Android 9 or newer)
- Locks again after a minute away

## Getting started
1. Install the APK and open PoolDrive.
2. Tap **+ Add account** and choose a provider.
3. Tap **Upload** to add files.
4. Optional: open **Menu > Sign in to sync**.

## Building it yourself
Register your own app with each provider you want to use, and add your own keys to the project. Keep keys, passwords and signing files out of public repositories.

## Good to know
- Downloads are saved to `Downloads/PoolDrive`.
- Anyone with a public link can open that file.
- If you forget the app password, clear the app's data and set it up again.
