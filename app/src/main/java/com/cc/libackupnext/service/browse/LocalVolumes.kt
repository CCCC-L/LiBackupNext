package com.cc.libackupnext.service.browse

import android.os.Environment
import android.os.storage.StorageManager
import com.cc.libackupnext.App
import com.cc.libackupnext.data.LocalVolume
import com.cc.libackupnext.data.PathSegment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地卷元数据：文件夹选择器第一屏与路径面包屑的数据来源。
 */
object LocalVolumes {

    /** 本地目录选择的默认起点：内部存储根目录。 */
    val localBrowseRoot: String
        get() = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')

    /**
     * 卷分类：既是第一屏上显示的名字，也决定先后。
     *
     * 「SD卡」只能靠**块设备**认（见 [isSdCard]），认不出来的可移除卷一律「外置存储」。
     */
    private enum class VolumeKind(val label: String, val order: Int) {
        INTERNAL("内部存储", 0),
        SD_CARD("SD卡", 2),
        EXTERNAL("外置存储", 3)
    }

    /** 共享挂载统一落在 /mnt 下；这里只认这个通用挂载域，不列举任何具体路径。 */
    private const val SHARE_PREFIX = "/mnt/"
    private const val MOUNTS_FILE = "/proc/mounts"

    /** 块设备主设备号：MMC（SD 卡）。SCSI 是 8（U 盘 / 移动硬盘），这里只认 MMC。 */
    private const val MMC_MAJOR = 179

    /**
     * 第一屏入口：主卷是「内部存储」，SD 卡叫「SD卡」、其余已挂载的卷叫「外置存储」，
     * /mnt 下的共享挂载按挂载表补到最后，allowRoot 时在内部存储之后补「根目录」("/")。
     * 未挂载或拿不到目录的卷跳过。
     *
     * @param internalRoot 覆盖「内部存储」的落点。看别的用户的空间时传
     *   `/data/media/<userId>`：那个用户的 FUSE 视图（`/storage/emulated/<id>`）
     *   只有他启动着才挂得上，物理路径才总是读得到。
     * @param extraShares 手动添加的自定义目录（不按存在性过滤），与共享挂载排重后一起按路径排序。
     */
    suspend fun list(
        allowRoot: Boolean,
        internalRoot: String? = null,
        extraShares: List<LocalVolume> = emptyList()
    ): List<LocalVolume> = withContext(Dispatchers.IO) { read(allowRoot, true, internalRoot, extraShares) }

    /** 系统卷枚举：只认已挂载、能拿到挂载点的卷，别把其它用户的模拟卷列出来。 */
    private fun systemVolumes(): List<Pair<LocalVolume, VolumeKind>> = runCatching {
        val context = App.application
        val manager = context.getSystemService(StorageManager::class.java)
        manager?.getStorageVolumes().orEmpty().mapNotNull { vol ->
            val path = runCatching { vol.getDirectory()?.absolutePath?.trimEnd('/') }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val state = runCatching { vol.getState() }.getOrNull()
            if (state != Environment.MEDIA_MOUNTED &&
                state != Environment.MEDIA_MOUNTED_READ_ONLY
            ) return@mapNotNull null
            val description = runCatching { vol.getDescription(context) }
                .getOrDefault("").orEmpty()
            val primary = runCatching { vol.isPrimary() }.getOrDefault(false)
            // 工作资料等其它用户的模拟卷不属于当前用户，别当成外置存储列出来
            if (!primary && runCatching { vol.isEmulated() }.getOrDefault(false)) {
                return@mapNotNull null
            }
            val kind = when {
                primary -> VolumeKind.INTERNAL
                // 只有确认是 MMC 设备才叫「SD卡」，其余都是「外置存储」
                isSdCard(path.substringAfterLast('/')) -> VolumeKind.SD_CARD
                else -> VolumeKind.EXTERNAL
            }
            // 只有主卷之外的 /mnt 挂载（厂商 / 模拟器共享目录）用系统描述当卷名，
            // 那里它是厂商给的挂载名，是唯一有意义的名字；其余卷用分类名
            val label = if (!primary && path.startsWith(SHARE_PREFIX) && description.isNotBlank()) {
                description
            } else {
                kind.label
            }
            LocalVolume(
                path = path,
                label = label,
                readOnly = state == Environment.MEDIA_MOUNTED_READ_ONLY
            ) to kind
        }
    }.getOrDefault(emptyList())

    /**
     * 确认可移除卷是不是SD卡
     * 按 `/proc/mounts` 找到这个卷对应的那一行，看源设备
     * `/dev/block/vold/public:<主设备号>,<次设备号>`：主设备号 179 是 MMC（SD 卡），
     * 8 是 SCSI（U 盘 / 移动硬盘）。
     *
     * 拿不到挂载表或格式不认识时返回 false，也就是算外置存储
     */
    private fun isSdCard(volumeId: String): Boolean = runCatching {
        File(MOUNTS_FILE).readLines().any { line ->
            val parts = line.split(' ')
            val source = parts.getOrNull(0).orEmpty()
            // 卷 id 的大小写由 blkid 给，两个挂载点理论上一致，这里不依赖这一点
            val mount = parts.getOrNull(1).orEmpty().replace("\\040", " ").trimEnd('/')
            mount.substringAfterLast('/').equals(volumeId, ignoreCase = true) &&
                    source.substringAfter("public:", "")
                        .substringBefore(',')
                        .toIntOrNull() == MMC_MAJOR
        }
    }.getOrDefault(false)

    /**
     * 共享挂载从 /proc/mounts 动态发现：路径和数量都由系统给出，不维护清单。
     * 只保留真实可列的目录，并排掉指向系统卷的软链与同一卷的另一个入口，
     * 空目录仍允许进入，免得刚挂载还没放文件时第一屏看不到它。
     */
    private fun discoverShares(knownPaths: List<String>): List<LocalVolume> = runCatching {
        File(MOUNTS_FILE).readLines().mapNotNull { line ->
            val mountPoint = line.split(' ').getOrNull(1)
                ?.replace("\\040", " ")
                ?.trimEnd('/')
                ?.takeIf { it.startsWith(SHARE_PREFIX) } ?: return@mapNotNull null
            val dir = File(mountPoint)
            if (!dir.isDirectory) return@mapNotNull null
            // canonicalPath 会解析软链：指向 /storage 的入口不算共享挂载
            val canonical = runCatching { dir.canonicalPath }
                .getOrDefault(mountPoint)
                .trimEnd('/')
            if (!canonical.startsWith(SHARE_PREFIX)) return@mapNotNull null
            // 读不到内容（权限 / 系统内部挂载）才跳过；空数组说明目录可浏览
            if (runCatching { dir.listFiles() }.getOrNull() == null) return@mapNotNull null
            if (isDuplicatedShare(canonical, knownPaths)) return@mapNotNull null
            LocalVolume(canonical, File(canonical).name)
        }.distinctBy { it.path }
    }.getOrDefault(emptyList())

    /** 共享入口排重：同一路径、已有卷的子路径、或与已有卷同名（大小写不敏感）。 */
    private fun isDuplicatedShare(path: String, knownPaths: List<String>): Boolean {
        val name = File(path).name
        return knownPaths.any { known ->
            path == known || path.startsWith("$known/") ||
                    File(known).name.equals(name, ignoreCase = true)
        }
    }

    /**
     * 组装第一屏 / 路径别名用的卷表。
     *
     * [includeShares] 只给展示用；修正新建目录归属时传 false，避免把共享目录
     * 当成 FUSE 外部存储去 chown，那里未必是 media_rw 的语义。
     */
    internal fun read(
        allowRoot: Boolean,
        includeShares: Boolean,
        internalRoot: String? = null,
        extraShares: List<LocalVolume> = emptyList()
    ): List<LocalVolume> {
        val system = systemVolumes()
            .distinctBy { it.first.path }
            .sortedWith(
                compareBy<Pair<LocalVolume, VolumeKind>> { it.second.order }
                    .thenBy { it.first.path }
            )
        val volumes = system.map { it.first }.toMutableList()
        // 内部存储固定在第一行：order 0 排最前，系统没报主卷就在最前补一个，
        // 保证第一屏永远能进内部存储
        if (system.none { it.second == VolumeKind.INTERNAL }) {
            volumes.add(0, LocalVolume(localBrowseRoot, VolumeKind.INTERNAL.label))
        }
        if (allowRoot) {
            volumes.add(1, LocalVolume("/", "根目录"))
        }
        if (includeShares) {
            val shares = discoverShares(volumes.map { it.path }).toMutableList()
            // 自定义目录不是挂载，不参与 discoverShares；只和已有卷 / 共享挂载 / 彼此按路径排重
            val known = (volumes.map { it.path } + shares.map { it.path }).toMutableSet()
            extraShares.forEach { extra ->
                val path = extra.path.trimEnd('/')
                if (path.isNotEmpty() && known.add(path)) {
                    shares.add(extra.copy(path = path))
                }
            }
            shares.sortedBy { it.path }.forEach { volumes.add(it) }
        }
        // 换落点放在最后：前面所有判断（去重、共享挂载排重）都按真实挂载点算。
        return if (internalRoot == null) {
            volumes
        } else {
            listOf(volumes[0].copy(path = internalRoot)) + volumes.drop(1)
        }
    }

    /**
     * 把本地绝对路径拆成可点的面包屑，每段自带要跳转的绝对目录，UI 只负责渲染。
     *
     * 显示名一律回查卷表：allowRoot=false 卷根整段换成卷名（内部存储 / 系统描述），
     * 只显示卷内相对层级；allowRoot=true 显示完整绝对路径，但某一段正好是卷根时
     * 也换成该卷名。点第一段（卷名）回到该卷根目录，回卷列表页走「..」。
     */
    fun pathSegments(
        path: String,
        allowRoot: Boolean,
        extraShares: List<LocalVolume> = emptyList()
    ): List<PathSegment> {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        val volumes = read(false, true, extraShares = extraShares).filter { it.path != "/" }
        val matched = if (allowRoot) null else {
            volumes
                .filter { path == it.path || path.startsWith("${it.path.trimEnd('/')}/") }
                .maxByOrNull { it.path.length }
        }
        return buildList {
            if (matched != null) {
                add(PathSegment(matched.label, matched.path))
                var current = matched.path.trimEnd('/')
                path.removePrefix(matched.path).trim('/')
                    .split('/')
                    .filter { it.isNotEmpty() }
                    .forEach { segment ->
                        current = "$current/$segment"
                        add(PathSegment(segment, current))
                    }
            } else {
                add(PathSegment("根目录", "/"))
                var current = ""
                parts.forEach { segment ->
                    current = "$current/$segment"
                    val label = volumes.firstOrNull {
                        it.path.equals(current, ignoreCase = true)
                    }?.label
                    add(PathSegment(label ?: segment, current))
                }
            }
        }
    }
}
