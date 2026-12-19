# Cloud build from a phone (no computer required)

This project includes a GitHub Actions workflow at `.github/workflows/build-apk.yml`.

1. Create a free GitHub account at https://github.com/signup using your phone browser.
2. Create a **public** repository named `CMFPayBridge` (the source contains no signing keys or passwords; public Actions builds use standard GitHub-hosted runners without charge).
3. In the repository choose **Add file → Upload files**, upload the contents of this project (including the hidden `.github` folder and its workflow file), and commit to `main`.
4. Open the repository's **Actions** tab. Select **Build CMF Pay Bridge APK** and, if it has not run automatically, choose **Run workflow**.
5. When the run completes successfully, open it, find **Artifacts**, and download `CMFPayBridge-debug-apk`. Extract the ZIP to get `app-debug.apk`.
6. Download the APK on the Nothing Phone (1) and install it. Android may ask you to allow installation from the browser or file manager.

This produces a debug APK for diagnostics, not a payment app. Do not publish personal data, credentials, or private logs in the repository or issue tracker.
