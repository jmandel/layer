Writing scripts for bigger jobs: counting, comparing, cleaning data, or anything with more than one step of logic.

js runs a whole program. It's modern JavaScript, run to the end, with:
  sh(cmd)            runs a shell command, returns its output as text
  read(path), write(path, text)    files, as the shell user
  http(url)          GET, returns the body as text
  print(...)         what you get back
There are no promises or timers to wait for: every call finishes before the next line. Example:
  const uids = Object.fromEntries(sh("pm list packages -U").split("\n").map(l => l.match(/package:(\S+) uid:(\d+)/)).filter(Boolean).map(m => [m[2], m[1]]));
  const rows = sh("dumpsys netstats detail").split("\n") ... ;
  print(rows.slice(0, 20).join("\n"));
Use sh for one-liners and js once you need maps, dates, JSON or sums. sh output here isn't cut, only what you print is.
When something works and could be useful again, save it with save_skill: say when to use it, then the working code.
