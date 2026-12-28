# PoolDrive

Pools the free storage of several Google Drive accounts. Keep this repository **private**:
it contains the app's signing key (debug.keystore).

## Google sign-in setup (once)
1. Open console.cloud.google.com and create a project.
2. APIs & Services > Library > enable **Google Drive API**.
3. Google Auth Platform: set the app name and your email, audience **External**.
4. Data Access: add the scope `https://www.googleapis.com/auth/drive.file`.
5. Clients > Create client > **Android**
   - Package name: `com.pooldrive.app`
   - SHA-1: `B4:EE:CD:2A:2D:21:6E:B1:C9:CA:0E:F4:16:D3:CF:77:F9:BF:0F:C1`
6. Audience: add each of your Gmail addresses as a test user (or publish the app).

## Get the APK
Push to the `main` branch, wait for Actions > Build APK to finish, then download
PoolDrive.apk from the Releases page.

## Using it
The Google account must already be added to your phone. Keep the app open while uploading.
The file list shows only files uploaded through this app.
