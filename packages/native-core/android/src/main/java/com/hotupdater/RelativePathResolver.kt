package com.hotupdater

import java.io.File

internal object RelativePathResolver {
    fun normalizeRelativePath(path: String): String? {
        if (path.isBlank() || path.indexOf('\u0000') >= 0 || path.contains('\\')) {
            return null
        }

        if (File(path).isAbsolute || startsWithDriveLetter(path)) {
            return null
        }

        // Archive directory entries conventionally end with one slash.
        val components = path.removeSuffix("/").split("/")
        if (components.any { it.isEmpty() || it == "." || it == ".." }) {
            return null
        }

        return components.joinToString("/")
    }

    private fun startsWithDriveLetter(path: String): Boolean =
        path.length >= 2 && path[1] == ':' && (path[0] in 'A'..'Z' || path[0] in 'a'..'z')

    /**
     * [resolveInside] for many paths under one [root], leaving out the paths
     * that are not inside it. Directories are resolved once, not per file.
     */
    fun resolveAllInside(
        root: File,
        relativePaths: Collection<String>,
    ): Map<String, File> {
        val directories = mutableMapOf<String, File?>()
        val resolved = HashMap<String, File>(relativePaths.size * 2)
        for (path in relativePaths) {
            if (normalizeRelativePath(path) != path) continue
            val name = path.substringAfterLast('/')
            val directory =
                directories.getOrPut(path.substringBeforeLast('/', "")) {
                    val parent = path.substringBeforeLast('/', "")
                    if (parent.isEmpty()) root else resolveInside(root, parent)
                } ?: continue
            resolved[path] = File(directory, name)
        }
        return resolved
    }

    fun resolveInside(
        root: File,
        relativePath: String,
    ): File? {
        val normalizedPath = normalizeRelativePath(relativePath) ?: return null
        val file = File(root, normalizedPath)
        return if (isInside(root, file)) file else null
    }

    fun isInside(
        root: File,
        file: File,
    ): Boolean {
        val rootPath = root.canonicalFile.path
        val filePath = file.canonicalFile.path
        return filePath == rootPath ||
            filePath.startsWith("$rootPath${File.separator}")
    }
}
