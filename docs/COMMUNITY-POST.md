# Marketplace Post

Text for the post in the Add-on Marketplace of the openHAB community. Copy everything inside the code block.

Title: `Google Drive Binding [5.0.0.0;6.0.0.0)`

For each new release update the version in the changelog and the JAR link at the end.

````markdown
![Backup thing channels](https://raw.githubusercontent.com/pierrecinema/openhab-binding-googledrive/main/docs/images/backup-thing-channels.png)

Uploads your openHAB backups to Google Drive and removes old backups there. Everything is set up in the openHAB UI: no shell scripts, no rclone, no sudo rules.

**Requires openHAB 5.0 or later.** Since 0.5.0 it uses no library that openHAB 5.3 removes (Jetty 9, Jackson 2, `javax.servlet`), so the same JAR is meant for 5.0 up to 5.3. Version 0.6.0 is tested on 5.2.1. Version 0.5.0 also started on 5.3.0.M6. Please tell me how it runs on 5.3.

## Features

- Login with a device code on google.com/device, no HTTPS or port forwarding needed
- Automatic upload of every new backup from `userdata/backup`, resumable for large files (8 MB chunks, continues after network errors)
- A backup is only uploaded when the ZIP file is complete. The binding opens the archive and checks every entry, so half-written files never reach Google Drive and never push a good backup out during cleanup
- Checksum check after the upload, files already in Google Drive are not uploaded twice
- Keeps the last _N_ backups in Google Drive, older ones go to the trash (or are deleted)
- Select a backup in Google Drive and download it back to the server, with checksum check. The binding does not restore it, the README explains how to do that with the restore script of openHAB
- Optional cleanup of the local backup folder. A local backup is only deleted when it is safely in Google Drive
- Minimal permission: the binding can only see the files it created itself
- Channels for status, progress, last upload, last file, size, number of backups in Drive, last error and storage quota
- Rule actions `uploadLatest()`, `uploadFile(fileName)`, `listDriveBackups()`, `downloadBackup(fileName)`, `cleanup()` and `logout`
- Dashboard widget with status, progress, an "Upload now" button and a button to select and download a backup
- English and German texts

## Setup in short

1. Copy the JAR into the `addons` folder (Docker: `/openhab/addons`). A restart is not needed.
1. Create your own OAuth client in the Google Cloud Console (one time, about 15 minutes, step by step in the README and in German in `ANLEITUNG-GOOGLE.md`).
1. Add the `account` bridge in openHAB, enter Client ID and Client secret and log in with the device code.
1. Add the `backup` thing. It watches the backup folder and uploads new backups on its own.

**Update:** delete the old JAR from the `addons` folder and copy the new one. Things, items and the Google login are kept.

## Changelog

### Version 0.6.0
- Select a backup in Google Drive and download it to `userdata/backup/download`, with a new channel, rule actions or the dashboard widget
- Existing things get the new channels automatically. To get the new button, replace the widget and set `downloadItem`

### Version 0.5.0
- No more Jetty: web requests use the HTTP client of Java itself, so the binding does not depend on libraries that openHAB 5.3 removes
- No changes for users, settings and Things stay as they are

### Version 0.4.1
- Dashboard widget: the "Upload now" button now really starts the upload

### Version 0.4.0
- Completed-archive check before every upload (thanks for the forum suggestion)
- Warning in the log and in the *Last Error* channel when a backup is still incomplete after 10 minutes

### Version 0.3.0
- New setting *Backups to Keep on Server* to clean the local backup folder, with a safety rule that never deletes a backup that is not in Google Drive

### Version 0.2.0
- Automatic resumable upload, checksum check, cleanup of old backups in Google Drive, channels and rule actions

### Version 0.1.0
- Account bridge with Google login and storage quota

## Resources

Documentation: https://github.com/pierrecinema/openhab-binding-googledrive
Guide in German: https://github.com/pierrecinema/openhab-binding-googledrive/blob/main/docs/ANLEITUNG-GOOGLE.md
Widget: https://github.com/pierrecinema/openhab-binding-googledrive/blob/main/widgets/googledrive_backup_card.yaml
Source and issues: https://github.com/pierrecinema/openhab-binding-googledrive

Problems and ideas are welcome here in the thread or as GitHub issue.

https://github.com/pierrecinema/openhab-binding-googledrive/releases/download/v0.6.0/org.openhab.binding.googledrive-0.6.0.jar
````
