package top.wkbin.taixu.harness.skill.importer

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import top.wkbin.taixu.core.model.AgentSkill

/** 从来源加载的一批候选技能。 */
data class LoadedSkillBatch(
    val origin: SkillOriginMetadata,
    val candidates: List<SkillImportCandidate>,
)

/** 安装到磁盘后的技能结果（调用方再经 `AgentSkillRepository.addCustom` 入库）。 */
data class InstalledSkillResult(
    val skill: AgentSkill,
    val installDir: File,
    val origin: SkillOriginMetadata,
    val dependencies: SkillDependencyReport,
    val replacedExisting: Boolean,
    val renamed: Boolean,
)

/** 上游更新检测结果。 */
sealed interface SkillUpdateCheckResult {
    data object NotTracked : SkillUpdateCheckResult
    data object UpToDate : SkillUpdateCheckResult
    data class UpdateAvailable(
        val candidate: SkillImportCandidate,
        val origin: SkillOriginMetadata,
        val changedLines: List<String>,
        val changedFiles: List<String>,
        val dependencies: SkillDependencyReport,
    ) : SkillUpdateCheckResult
}

/**
 * 多生态技能一键导入、依赖扫描、更新检测与导出门面。
 * 不直接依赖 Room DAO，安装结果返回 [AgentSkill] 交由上层仓储持久化。
 *
 * Adapted from wangzan101/Mika (Apache-2.0, commit fa9e538).
 */
class SkillEcosystemImporter(
    private val fetcher: SkillSourceFetcher,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** 自动识别单行 URL / GitHub 短引用或粘贴的技能正文。 */
    fun load(input: String, kind: String? = null): LoadedSkillBatch {
        val trimmed = input.trim()
        val singleLineLink = trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
            .singleOrNull()
            ?.takeIf { SkillSourceFetcher.parseGitHubRef(it) != null || it.startsWith("https://") || it.startsWith("http://") }
        val fetched = if (singleLineLink != null) fetcher.fetch(singleLineLink, clock(), kind) else fetcher.fromText(trimmed, clock())
        return LoadedSkillBatch(fetched.origin, SkillEcosystemDiscovery.discover(fetched.tree, fetched.focus))
    }

    fun loadBytes(
        name: String,
        bytes: ByteArray,
        kind: String = SkillOriginMetadata.KIND_FILE,
    ): LoadedSkillBatch {
        val fetched = fetcher.fromBytes(name, bytes, clock(), kind)
        return LoadedSkillBatch(fetched.origin, SkillEcosystemDiscovery.discover(fetched.tree, fetched.focus))
    }

    fun loadFolder(name: String, files: Map<String, ByteArray>): LoadedSkillBatch {
        val fetched = fetcher.fromFolder(name, files, clock())
        return LoadedSkillBatch(fetched.origin, SkillEcosystemDiscovery.discover(fetched.tree, fetched.focus))
    }

    fun scanDependencies(candidate: SkillImportCandidate): SkillDependencyReport =
        SkillDependencyScanner.scan(candidate.markdown, candidate.files, candidate.mcp)

    /** 将候选技能落盘至 [installRootDir] 并生成对应的 [AgentSkill]。 */
    fun installCandidate(
        candidate: SkillImportCandidate,
        origin: SkillOriginMetadata,
        installRootDir: File,
        guestRootPrefix: String = "/attachments/skills",
        builtinNames: Set<String> = emptySet(),
    ): InstalledSkillResult {
        require(candidate.blocked == null) { "Skill candidate is blocked: ${candidate.blocked}" }
        installRootDir.mkdirs()

        var dirName = candidate.name
        var renamed = false
        if (dirName in builtinNames) {
            dirName = "${dirName.take(55)}-imported"
            renamed = true
        }
        var targetDir = File(installRootDir, dirName)
        var replaced = false
        if (targetDir.exists()) {
            val existingOrigin = readOrigin(targetDir)
            val sameUpstream = existingOrigin?.url != null &&
                existingOrigin.url == origin.url &&
                existingOrigin.path == candidate.path
            if (sameUpstream) {
                replaced = true
            } else {
                var idx = 2
                while (File(installRootDir, "${dirName.take(60)}-$idx").exists()) idx++
                dirName = "${dirName.take(60)}-$idx"
                targetDir = File(installRootDir, dirName)
                renamed = true
            }
        }
        if (replaced) targetDir.deleteRecursively()
        targetDir.mkdirs()

        File(targetDir, SkillImportCandidate.SKILL_FILE).writeText(candidate.markdown, Charsets.UTF_8)
        candidate.files.forEach { (rel, bytes) ->
            if (!SkillTree.isSafePath(rel) || rel == SkillOriginMetadata.ORIGIN_FILE_NAME) return@forEach
            val dest = File(targetDir, rel)
            dest.parentFile?.mkdirs()
            dest.writeBytes(bytes)
        }

        val deps = scanDependencies(candidate)
        val savedOrigin = origin.copy(
            path = candidate.path,
            treeHash = candidate.treeHash,
            license = candidate.license,
            adapters = candidate.fixes,
            displayName = candidate.displayName,
            manualOnly = candidate.manualOnly,
            mcp = candidate.mcp,
            importedAt = clock(),
            dependencies = deps,
        )
        File(targetDir, SkillOriginMetadata.ORIGIN_FILE_NAME).writeText(savedOrigin.encode(), Charsets.UTF_8)

        val guestPath = "${guestRootPrefix.trimEnd('/')}/$dirName"
        val promptSuffix = "\n\n【Skill 资源目录】$guestPath\n如需执行该 Skill 附带的脚本，请先检查脚本内容与参数，再从此目录调用。"
        val skill = AgentSkill(
            id = "custom_" + UUID.randomUUID().toString().take(8),
            name = dirName,
            description = candidate.description.ifBlank { "导入的 Skill" }.take(1024),
            systemPrompt = candidate.markdown + promptSuffix,
            isBuiltin = false,
            category = "自定义",
            resourcePath = targetDir.absolutePath,
        )
        return InstalledSkillResult(skill, targetDir, savedOrigin, deps, replaced, renamed)
    }

    fun readOrigin(installDir: File): SkillOriginMetadata? {
        val file = File(installDir, SkillOriginMetadata.ORIGIN_FILE_NAME)
        if (!file.isFile) return null
        return runCatching { SkillOriginMetadata.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    /** 检查已安装技能是否存在上游更新（跟随分支/标签，不钉死在导入 commit）。 */
    fun checkUpdate(installDir: File): SkillUpdateCheckResult {
        val origin = readOrigin(installDir) ?: return SkillUpdateCheckResult.NotTracked
        val url = origin.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: return SkillUpdateCheckResult.NotTracked
        val source = if (origin.kind == SkillOriginMetadata.KIND_GITHUB || SkillSourceFetcher.parseGitHubRef(url) != null) {
            val gh = SkillSourceFetcher.parseGitHubRef(url) ?: return SkillUpdateCheckResult.NotTracked
            "${gh.owner}/${gh.repo}" + (origin.ref?.let { "@$it" } ?: "")
        } else {
            url
        }
        val fetched = fetcher.fetch(source, clock(), origin.kind)
        val discovered = SkillEcosystemDiscovery.discover(fetched.tree, fetched.focus)
        val path = origin.path
        val upstream = if (path == null) {
            discovered.singleOrNull()
        } else {
            discovered.firstOrNull { it.path == path } ?: path.takeIf(String::isNotEmpty)?.let {
                SkillEcosystemDiscovery.discover(fetched.tree, it).firstOrNull { c -> c.path == path }
            }
        } ?: throw IOException("Skill not found upstream: ${origin.label()}")

        val localFiles = readLocalTree(installDir)
        val localHash = SkillTree.hash(localFiles)
        if (upstream.treeHash == origin.treeHash && upstream.treeHash == localHash) {
            return SkillUpdateCheckResult.UpToDate
        }
        val localMd = localFiles[SkillImportCandidate.SKILL_FILE]?.decodeToString().orEmpty()
        val localExtras = localFiles - SkillImportCandidate.SKILL_FILE
        val changedFiles = (upstream.files.keys + localExtras.keys)
            .filter { key -> !(upstream.files[key]?.contentEquals(localExtras[key]) ?: false) }
            .sorted()
        val deps = scanDependencies(upstream)
        return SkillUpdateCheckResult.UpdateAvailable(
            candidate = upstream,
            origin = fetched.origin.copy(kind = origin.kind),
            changedLines = changedLines(localMd, upstream.markdown),
            changedFiles = changedFiles,
            dependencies = deps,
        )
    }

    /** 将本地技能目录导出为标准 `<skillName>/` ZIP（排除 `.taixu-origin.json`）。 */
    fun exportZip(installDir: File, skillName: String = installDir.name): ByteArray {
        val localFiles = readLocalTree(installDir)
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            localFiles.toSortedMap().forEach { (rel, bytes) ->
                zos.putNextEntry(ZipEntry("$skillName/$rel"))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun readLocalTree(installDir: File): Map<String, ByteArray> {
        if (!installDir.isDirectory) return emptyMap()
        val out = LinkedHashMap<String, ByteArray>()
        installDir.walkTopDown().filter { it.isFile }.forEach { file ->
            val rel = file.relativeTo(installDir).invariantSeparatorsPath
            if (rel == SkillOriginMetadata.ORIGIN_FILE_NAME || !SkillTree.isSafePath(rel)) return@forEach
            out[rel] = file.readBytes()
        }
        return out
    }

    companion object {
        fun changedLines(old: String, new: String): List<String> {
            val before = old.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
            val after = new.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
            return after.filter { it !in before }.map { "+ $it" } + before.filter { it !in after }.map { "- $it" }
        }
    }
}
