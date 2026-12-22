Finding, sorting and changing files, photos and downloads.

- Media index (fast, has dates): content query --uri content://media/external/images/media --projection _data:_size:datetaken:width:height:bucket_display_name --where "datetaken > <ms>" --sort "datetaken DESC" | head -50
  Video: content://media/external/video/media (adds duration). Audio: content://media/external/audio/media.
- By name or age: find /sdcard -iname '*boarding*' -mtime -30
- Text in files: grep -ril "invoice" /sdcard/Download /sdcard/Documents
- Unzip: unzip -l file.zip ; tar -tzf. Checksums: md5sum.
- After you add, move or remove media, refresh the index: content call --uri content://media --method scan_file --arg /sdcard/<path>
- To see what's in a photo or PDF, open it: open(target "file:///sdcard/...") may be refused; open Photos or Files and find it by date, then look.
- Bursts and near-duplicates: group by time (under 3 s apart) and size, then look at each group before choosing.
Move rather than delete, unless told to delete.
