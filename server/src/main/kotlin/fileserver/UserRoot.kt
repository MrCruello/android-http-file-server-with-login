package fileserver

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** An error to report to the client. [conflicts] names items that already exist. */
class HttpError(val status: Int, message: String, val conflicts: List<String> = emptyList()) : Exception(message)

/**
 * A user's home folder. Every path a client sends goes through [resolve], which is what keeps
 * users inside their own folder.
 */
class UserRoot(path: String) {
    val root: File = File(path).canonicalFile

    init {
        if (!root.isDirectory) throw HttpError(503, "Your home folder is not available on the device.")
    }

    /** Turns a decoded client path ("/a/b") into a file, refusing anything outside the home folder. */
    fun resolve(path: String): File {
        if ('\u0000' in path) throw HttpError(400, "Invalid path.")
        val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
        if (".." in parts) throw HttpError(400, "Invalid path.")
        if (parts.isEmpty()) return root
        val parent = File(root, parts.dropLast(1).joinToString("/")).canonicalFile
        // The last part is not canonicalised in the result, so deleting a link deletes the link.
        val file = File(parent, parts.last())
        if (!contains(parent) || !contains(file.canonicalFile)) throw HttpError(403, "Outside your home folder.")
        return file
    }

    /** Like [resolve], but for operations that would remove or replace the item itself. */
    fun resolveItem(path: String): File = resolve(path).also {
        if (it == root) throw HttpError(403, "The home folder itself cannot be changed.")
    }

    fun list(dir: File): List<File> {
        if (!dir.exists()) throw HttpError(404, "Folder not found.")
        if (!dir.isDirectory) throw HttpError(400, "Not a folder.")
        val files = dir.listFiles() ?: throw HttpError(403, "Android does not allow access to this folder.")
        return files.filter { it.path !in FileOps.activeTemps && (!Files.isSymbolicLink(it.toPath()) || contains(it.canonicalFile)) }
    }

    /** The path of [file] as the client sees it, without a trailing slash; "" for the home folder. */
    fun clientPath(file: File): String = file.path.removePrefix(root.path.trimEnd('/')).let { if (it == "/") "" else it }

    private fun contains(canonical: File): Boolean = canonical.toPath().startsWith(root.toPath())
}

object FileOps {
    /** Paths of half-written files, hidden from listings while they are being written. */
    val activeTemps: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun exists(f: File): Boolean = Files.exists(f.toPath(), NOFOLLOW_LINKS)

    fun checkName(name: String): String {
        if (name.isBlank() || name == "." || name == ".." || '/' in name || '\u0000' in name) {
            throw HttpError(400, "Invalid name.")
        }
        return name
    }

    /** Runs [write] on a temp file or folder next to [target], then puts it in place. */
    inline fun <T> viaTemp(target: File, replace: Boolean, write: (File) -> T): T {
        val tmp = newTemp(target)
        activeTemps += tmp.path
        try {
            val result = write(tmp)
            commit(tmp, target, replace)
            return result
        } finally {
            deleteTree(tmp)
            activeTemps -= tmp.path
        }
    }

    fun newTemp(target: File) = File(target.parentFile, ".fs-${UUID.randomUUID()}.part")

    fun commit(tmp: File, target: File, replace: Boolean) {
        if (exists(target) && !replace) throw HttpError(409, "Already exists.", listOf(target.name))
        withFolderAside(target, tmp.isDirectory) { Files.move(tmp.toPath(), target.toPath(), ATOMIC_MOVE) }
    }

    /**
     * A rename replaces an existing file in one step, but cannot replace a folder. In that case
     * the old item is set aside first and put back if the rename fails.
     */
    private inline fun withFolderAside(target: File, incomingIsDir: Boolean, rename: () -> Unit) {
        if (!exists(target) || (!incomingIsDir && !target.isDirectory)) return rename()
        val aside = newTemp(target)
        activeTemps += aside.path
        try {
            Files.move(target.toPath(), aside.toPath(), ATOMIC_MOVE)
            try {
                rename()
            } catch (e: Exception) {
                Files.move(aside.toPath(), target.toPath(), ATOMIC_MOVE)
                throw e
            }
            deleteTree(aside)
        } finally {
            activeTemps -= aside.path
        }
    }

    /** Moves or copies [src] to exactly [target]. */
    fun transfer(src: File, target: File, move: Boolean, replace: Boolean, deep: Boolean = true) {
        if (!exists(src)) throw HttpError(404, "${src.name} was not found.")
        val parent = target.parentFile
        if (parent == null || !parent.isDirectory) throw HttpError(409, "The destination folder does not exist.")
        if (exists(target) && same(src, target)) {
            // Android storage ignores case, so "a" -> "A" finds the item itself.
            if (move && src.parentFile == parent && src.name != target.name && src.name.equals(target.name, true)) {
                val tmp = newTemp(target)
                Files.move(src.toPath(), tmp.toPath(), ATOMIC_MOVE)
                Files.move(tmp.toPath(), target.toPath(), ATOMIC_MOVE)
                return
            }
            throw HttpError(403, "Source and destination are the same.")
        }
        if (src.isDirectory && isWithin(parent, src)) {
            throw HttpError(409, "A folder cannot be put inside itself.")
        }
        if (exists(target)) {
            if (!replace) throw HttpError(409, "Already exists.", listOf(target.name))
            if (isWithin(src, target)) throw HttpError(409, "This would replace the folder that contains ${src.name}.")
        }
        if (move) {
            try {
                withFolderAside(target, src.isDirectory) { Files.move(src.toPath(), target.toPath(), ATOMIC_MOVE) }
                return
            } catch (_: IOException) {
                // Different volume (phone storage <-> SD card): copy, then delete the original.
            }
        }
        viaTemp(target, replace) { copyTree(src, it, deep) }
        if (move) deleteTree(src)
    }

    fun deleteTree(f: File) {
        if (!exists(f)) return
        Files.walkFileTree(f.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun copyTree(src: File, dst: File, deep: Boolean) {
        val from = src.canonicalFile.toPath()
        if (Files.isDirectory(from) && !deep) {
            Files.createDirectory(dst.toPath())
            return
        }
        Files.walkFileTree(from, object : SimpleFileVisitor<Path>() {
            private fun map(p: Path): Path = if (p == from) dst.toPath() else dst.toPath().resolve(from.relativize(p).toString())

            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.createDirectory(map(dir))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                // Links inside a copied folder are skipped: they could point outside the home folder.
                if (attrs.isRegularFile) {
                    val out = map(file)
                    Files.copy(file, out)
                    out.toFile().setLastModified(attrs.lastModifiedTime().toMillis())
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    /** "photo.jpg" -> "photo (2).jpg", the first that is free. */
    fun freeName(target: File): File {
        if (!exists(target)) return target
        val dot = if (target.isDirectory) -1 else target.name.lastIndexOf('.')
        val base = if (dot > 0) target.name.substring(0, dot) else target.name
        val ext = if (dot > 0) target.name.substring(dot) else ""
        return generateSequence(2) { it + 1 }.map { File(target.parentFile, "$base ($it)$ext") }.first { !exists(it) }
    }

    private fun same(a: File, b: File): Boolean = try {
        Files.isSameFile(a.toPath(), b.toPath())
    } catch (_: IOException) {
        false
    }

    /** Whether [f] is [ancestor] or somewhere below it. Compares real files, so letter case does not matter. */
    private fun isWithin(f: File, ancestor: File): Boolean =
        generateSequence(f.absoluteFile) { it.parentFile }.any { exists(it) && same(it, ancestor) }
}
