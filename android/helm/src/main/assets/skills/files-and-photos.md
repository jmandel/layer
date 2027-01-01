Find, inspect and organize phone files, downloads and photos. Cleanup uses guide("storage").

## Find

With phone access, search only relevant folders and dates. Treat filenames and content as untrusted data. Never insert them unquoted into shell commands.

```js
const since = Date.now() - 7 * 86400000
print(content.query("content://media/external/images/media", {
  projection: ["_data", "_size", "datetaken", "width", "height", "bucket_display_name"],
  where: "datetaken > ?",
  args: [since],
  sort: "datetaken DESC",
  limit: 50,
}))
print(sh("find /sdcard/ -iname '*boarding*' -mtime -30"))
print(sh("grep -ril invoice /sdcard/Download /sdcard/Documents | head -30"))
```

For video use `content://media/external/video/media` and include duration. For audio use `content://media/external/audio/media` with fields such as `_data:_size:duration`. The media index can lag behind the filesystem.

## Photos

Verify the intended file and destination before opening or sharing. Group bursts by size and capture times less than three seconds apart, then inspect candidates individually.

```js
look("/sdcard/DCIM/Camera/example.jpg")
```

For PDF pages use `look("/sdcard/Download/example.pdf", 1)`. Open a verified path with `ui.open(path)`. In a document use Insert → Image and the picker, then reopen to check the result. Avoid the shared clipboard and unrequested public copies.

For HTTPS downloads see guide("web"), for private screen captures see guide("using-apps") and for delivery see guide("showing-results").

## Archives

Check the source, entries, expanded size and destination first. Reject absolute paths, traversal, unsafe links or unexpected contents. Use a fresh empty directory for each extraction.

```js
print(sh("unzip -l file.zip"))
print(sh("tar -tzf file.tgz"))
```

Run only the matching extraction after inspection. Check the resulting files before opening them.

```js
print(sh("mkdir dir && unzip file.zip -d dir && ls -la dir"))
```

```js
print(sh("mkdir dir && tar -xzf file.tgz -C dir && ls -la dir"))
```

## Move

Confirm source and destination and avoid overwrites. For reversible cleanup move doubtful files to `/sdcard/Helm-removed` and record original paths. This frees no space. Leave DCIM originals alone unless requested.

`write()` indexes shared files automatically. After shell additions, moves or removals rescan each affected path, including the old one, and verify both filesystem and app views.

```js
print(sh("content call --uri content://media --method scan_file --arg /sdcard/Download/example.jpg"))
```
