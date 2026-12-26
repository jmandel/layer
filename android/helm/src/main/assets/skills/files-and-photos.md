Finding, sorting and changing files, photos and downloads.

- Media index (fast, has dates): content query --uri content://media/external/images/media --projection _data:_size:datetaken:width:height:bucket_display_name --where "datetaken > <ms>" --sort "datetaken DESC" | head -50
  Video: content://media/external/video/media (adds duration). Audio: content://media/external/audio/media.
- By name or age: find /sdcard -iname '*boarding*' -mtime -30
- Text in files: grep -ril "invoice" /sdcard/Download /sdcard/Documents
- Unzip: unzip -l file.zip ; tar -tzf. Checksums: md5sum.
- What you save with write() shows up in apps by itself. After sh adds, moves or removes files, refresh the index: content call --uri content://media --method scan_file --arg /sdcard/<path>
- To see what's in a photo or a PDF page: look("/sdcard/...", page). To open a file in an app: ui.open("/sdcard/...").
- Bursts and near-duplicates: group by time (under 3 s apart) and size, then look at each group before choosing.
Move rather than delete, unless told to delete.

- With Commands and phone control, http(url, {saveTo:"/sdcard/Download/photo.png", expectedType:"image/png"}) saves a complete HTTPS file and indexes shared downloads. A simple filename goes under /data/local/tmp/helm/downloads/. The default limit is 25 MiB. Optional maxBytes goes up to 64 MiB. Choose a new name unless replacement is intended (overwrite:true). Check file type, size and contents before insertion. Never pass binary through strings.
- In a document use Insert → Image and the picker. Avoid copying through the shared clipboard. Verify the saved document before removing only temporary files you created.

For an image from an app on your hidden screen use const shot = ui.capture() or pass an element or screen-pixel rectangle. copy(shot.path,"linux:/tmp/image.png") transfers it privately to Linux. ui.open(shot.path,{app:"com.example.editor",action:"android.intent.action.SEND"}) requests an import. Verify the destination. The handle expires at run end or after 30 minutes. Never paste images or save a public copy unless the owner explicitly asks for an export.
