package com.javiersc.mokoki.scmap

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.Arrays
import java.util.regex.Pattern


/**
 * Utility class to parse Source Debug Extensions and enhance stack traces.
 *
 * Note that only the first stratum is parsed and used.
 *
 * @author Michael Schierl
 */
internal class SMAPSourceDebugExtension private constructor(value: String) {
    private val generatedFileName: String
    private val firstStratum: String
    private val fileinfo: MutableMap<Int, FileInfo> = HashMap()
    private val reverseLineMapping: MutableMap<Int, IntArray> = HashMap()

    init {
        val lines = value.split("\n".toRegex()).dropLastWhile { it.isEmpty() }
            .toTypedArray()
        require(!(lines[0] != "SMAP" || !lines[3].startsWith("*S ") || lines[4] != "*F")) { value }
        generatedFileName = lines[1]
        firstStratum = lines[3].substring(3)
        var idx = 5
        while (!lines[idx].startsWith("*")) {
            var infoline = lines[idx++]
            var path: String? = null
            if (infoline.startsWith("+ ")) {
                path = lines[idx++]
                infoline = infoline.substring(2)
            }
            val pos = infoline.indexOf(" ")
            val filenum = infoline.substring(0, pos).toInt()
            val name = infoline.substring(pos + 1)
            fileinfo[filenum] = FileInfo(name, path ?: name)
        }
        if (lines[idx] == "*L") {
            idx++
            var lastLFI = 0
            while (!lines[idx].startsWith("*")) {
                val m = LINE_INFO_PATTERN.matcher(lines[idx++])
                require(m.matches()) { lines[idx - 1] }
                val inputStartLine = m.group(1).toInt()
                val lineFileID = if (m.group(2) == null) lastLFI else m.group(2).toInt()
                val repeatCount = if (m.group(3) == null) 1 else m.group(3).toInt()
                val outputStartLine = m.group(4).toInt()
                val outputLineIncrement = if (m.group(5) == null) 1 else m.group(5).toInt()
                for (i in 0 until repeatCount) {
                    val inputMapping = intArrayOf(lineFileID, inputStartLine + i)
                    val baseOL = outputStartLine + i * outputLineIncrement
                    for (ol in baseOL until baseOL + outputLineIncrement) {
                        if (!reverseLineMapping.containsKey(ol)) reverseLineMapping[ol] =
                            inputMapping
                    }
                }
                lastLFI = lineFileID
            }
        }
    }

    private class FileInfo(val name: String, val path: String)
    companion object {
        /**
         * Enhance a stack trace with information from source debug extensions.
         *
         * @param t
         * Throwable whose stack trace should be enhanced
         * @param cl
         * Class loader to load source debug extensions from
         * @param keepOriginalFrames
         * Whether to keep the original frames referring to Java source
         * or drop them
         * @param packageNames
         * Names of packages that should be scanned for source debug
         * extensions, or empty to scan all packages
         * @throws IOException
         * if an I/O error occurs
         */
        @Throws(IOException::class)
        fun enhanceStackTrace(
            t: Throwable,
            cl: ClassLoader,
            keepOriginalFrames: Boolean,
            vararg packageNames: String
        ): List<SMAPSourceDebugExtension>  {
            return enhanceStackTrace(
                t,
                HashMap<String?, SMAPSourceDebugExtension?>(),
                cl,
                keepOriginalFrames,
                *packageNames,
            )
        }

        /**
         * Enhance a stack trace with information from source debug extensions.
         * Provide a custom cache of already resolved and parsed source debug
         * extensions, to avoid parsing them for every new exception.
         *
         * @param t
         * Throwable whose stack trace should be enhanced
         * @param cache
         * Cache to be used and filled
         * @param cl
         * Class loader to load source debug extensions from
         * @param keepOriginalFrames
         * Whether to keep the original frames referring to Java source
         * or drop them
         * @param packageNames
         * Names of packages that should be scanned for source debug
         * extensions, or empty to scan all packages
         * @throws IOException
         * if an I/O error occurs
         */
        @Throws(IOException::class)
        fun enhanceStackTrace(
            t: Throwable?,
            cache: MutableMap<String?, SMAPSourceDebugExtension?>,
            cl: ClassLoader,
            keepOriginalFrames: Boolean,
            vararg packageNames: String
        ): List<SMAPSourceDebugExtension> {
            val elements = t!!.stackTrace
            var newElements: MutableList<StackTraceElement>? = null
            val maps = mutableListOf<SMAPSourceDebugExtension?>()
            for (i in elements.indices) {
                val className = elements[i].className
                var smap = cache[className]
                if (smap == null) {
                    var found = false
                    for (packageName in packageNames) {
                        if (className.startsWith("$packageName.")) {
                            found = true
                            break
                        }
                    }
                    if (found || packageNames.size == 0) {
                        val `in` = cl.getResourceAsStream(className.replace('.', '/') + ".class")
                        if (`in` != null) {
                            var value = extractSourceDebugExtension(`in`)
                            `in`.close()
                            if (value != null) {
                                value = value.replace("\r\n?".toRegex(), "\n")
                                if (value.startsWith("SMAP\n")) {
                                    smap = SMAPSourceDebugExtension(value)
                                    cache[className] = smap
                                }
                            }
                        }
                    }
                }
                var newFrame: StackTraceElement? = null
                if (smap != null) {
                    val inputLineInfo = smap.reverseLineMapping[elements[i].lineNumber]
                    if (inputLineInfo != null && elements[i].fileName == smap.generatedFileName) {
                        val inputFileInfo = smap.fileinfo[inputLineInfo[0]]
                        if (inputFileInfo != null) {
                            newFrame = StackTraceElement(
                                "[" + smap.firstStratum + "]",
                                inputFileInfo.path,
                                inputFileInfo.name,
                                inputLineInfo[1],
                            )
                        }
                    }
                }
                if (newFrame != null) {
                    if (newElements == null) {
                        newElements = ArrayList(Arrays.asList(*elements).subList(0, i))
                    }
                    if (keepOriginalFrames) newElements.add(elements[i])
                    newElements.add(newFrame)
                } else newElements?.add(elements[i])
                maps.add(smap)
            }
            if (newElements != null) {
                t.stackTrace = newElements.toTypedArray()
            }
            if (t.cause != null) enhanceStackTrace(
                t.cause,
                cache,
                cl,
                keepOriginalFrames,
                *packageNames,
            )
            return maps.filterNotNull()
        }

        /**
         * Extract source debug extension from a class file, provided as an input
         * stream
         *
         * @param in
         * Input stream to read the class file
         * @return Source debug extension as a String, or `null` if none
         * was found.
         * @throws IOException
         * if an I/O error occurs
         */
        //    // ASM version of the same method:
        //    private static String extractSourceDebugExtension0(InputStream in) throws IOException {
        //        ClassReader cr = new ClassReader(in);
        //        final String[] result = new String[1];
        //        cr.accept(new ClassVisitor(Opcodes.ASM4) {
        //            @Override
        //            public void visitSource(String source, String debug) {
        //                result[0] = debug;
        //            }
        //        }, 0);
        //        return result[0];
        //    }
        @Throws(IOException::class)
        private fun extractSourceDebugExtension(`in`: InputStream): String? {
            val dis = DataInputStream(`in`)
            val isSourceDebugExtension: BooleanArray
            dis.skipBytes(8)

            // read constant pool
            isSourceDebugExtension = BooleanArray(dis.readUnsignedShort())
            val skipSizes = intArrayOf(0, 0, 2, 4, 4, 0, 0, 2, 2, 4, 4, 4, 4, 2, 2, 3, 2, 2, 4)
            run {
                var i = 1
                while (i < isSourceDebugExtension.size) {
                    val type = dis.readByte()
                    var skipSize: Int
                    if (type.toInt() == 1) {
                        val value = dis.readUTF()
                        isSourceDebugExtension[i] = value == "SourceDebugExtension"
                        skipSize = 0
                    } else if (type.toInt() == 5 || type.toInt() == 6) {
                        skipSize = 8
                        i++
                    } else if (type > 1 && type < 19) {
                        skipSize = skipSizes[type.toInt()]
                    } else {
                        skipSize = 2
                    }
                    dis.skipBytes(skipSize)
                    i++
                }
            }
            dis.skipBytes(6)
            val ifaces = dis.readUnsignedShort()
            dis.skipBytes(2 * ifaces)

            // skip fields and methods
            for (k in 0..1) {
                val count = dis.readUnsignedShort()
                for (i in 0 until count) {
                    dis.skipBytes(6)
                    val attrCount = dis.readUnsignedShort()
                    for (j in 0 until attrCount) {
                        dis.skipBytes(2)
                        val skip = dis.readInt()
                        dis.skipBytes(skip)
                    }
                }
            }

            // read attributes and find SourceDebugExtension
            val attrCount = dis.readUnsignedShort()
            for (i in 0 until attrCount) {
                val idx = dis.readUnsignedShort()
                val len = dis.readInt()
                if (isSourceDebugExtension[idx]) {
                    val buf = ByteArray(len)
                    dis.readFully(buf)
                    return String(buf, Charset.defaultCharset())
                } else {
                    dis.skipBytes(len)
                }
            }
            return null
        }

        private val LINE_INFO_PATTERN =
            Pattern.compile("([0-9]+)(?:#([0-9]+))?(?:,([0-9]+))?:([0-9]+)(?:,([0-9]+))?")
    }
}
