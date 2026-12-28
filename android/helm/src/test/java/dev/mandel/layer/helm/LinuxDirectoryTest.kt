package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class LinuxDirectoryTest {
    private fun row(name: String, type: String = "f") = listOf(type, "23", "123.456", name, "").joinToString("\u0000")

    @Test fun generatedFilesAreCountedAndRecoverable() {
        val folders = listOf(".venv", ".git", ".cache", ".matplotlib", "__pycache__", "node_modules", "venv", "env", "x.egg-info", "in")
        val files = listOf(".secret", "a.pyc", "b.pyo", "c.tmp", "d.swp", "e~")
        val data = folders.joinToString("") { row(it, "d") } + files.joinToString("") { row(it) } + row("out.csv")
        val normal = parseLinuxDirectory(data, "", false)
        assertEquals(listOf("out.csv"), normal.entries.map { it.path })
        assertEquals(folders.size + files.size, normal.hiddenCount)
        val all = parseLinuxDirectory(data, "", true)
        assertEquals(normal.hiddenCount, all.hiddenCount)
        assertEquals(normal.hiddenCount + 1, all.entries.size)
        assertFalse(all.truncated)
        assertEquals("sub/in", parseLinuxDirectory(row("in", "d"), "sub", false).entries.single().path)
        assertEquals("in", parseLinuxDirectory(row("in"), "", false).entries.single().path)
    }

    @Test fun onlyCompleteDirectChildrenAreShownWithDirectoriesFirst() {
        val name = "  a\tb\nc'\u001e "
        val data = row(name) + row("link", "l") + row("..", "d") + row("x/y") + row("z", "d") +
            row("bad").replace("23", "bad") + row("incomplete").dropLast(1)
        val listing = parseLinuxDirectory(data, "sub", true)
        assertTrue(listing.truncated)
        assertEquals(listOf("sub/z", "sub/$name"), listing.entries.map { it.path })
        assertEquals(23L, listing.entries.last().size)
        assertEquals(123456L, listing.entries.last().mtimeMs)
        assertEquals(LinuxDirListing(), parseLinuxDirectory("", "", false))
        assertTrue(parseLinuxDirectory(row("a"), "", false, truncated = true).truncated)
    }
}
