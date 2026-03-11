package com.github.only52607.mybatissqlpreviewer.mybatis.util

import com.github.only52607.mybatissqlpreviewer.model.ExtendedRootObject
import com.github.only52607.mybatissqlpreviewer.model.StatementPath
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.intellij.openapi.project.Project
import com.intellij.psi.xml.XmlComment
import com.intellij.psi.xml.XmlTag
import com.intellij.psi.xml.XmlText
import ognl.Ognl
import ognl.OgnlContext
import ognl.OgnlException

class SqlGenerator(
    val project: Project,
    val statementPath: StatementPath
) {
    private val gson = Gson()

    private val mapperFile by lazy {
        project.findMybatisMapperXml(statementPath.namespace)
            ?: throw RuntimeException("未找到MyBatis映射文件: ${statementPath.namespace}")
    }

    private val warnings = mutableListOf<String>()

    private fun getValueOrDefault(
        expression: String,
        context: OgnlContext,
        root: Any,
        defaultValue: Any?,
    ): Any? {
        return try {
            Ognl.getValue(expression, context, root)
        } catch (e: OgnlException) {
            warnings.add("Failed to evaluate OGNL expression: '$expression'. Error: ${e.reason}. Using default value: '$defaultValue'")
            defaultValue
        }
    }

    fun generate(parameterJson: String): Pair<String, List<String>> {
        val parameterInfo = ParameterAnalyzer.getStatementParameterInfo(project, statementPath)
        val rootObject = parameterInfo.createRootObject(gson.fromJson(parameterJson, JsonElement::class.java))
        return generate(rootObject)
    }

    fun generate(rootObject: Any?): Pair<String, List<String>> {
        val statementTag = mapperFile.findMybatisStatementById(statementPath.statementId)
            ?: throw RuntimeException("Statement tag not found: ${statementPath.statementId}")
        val sql = processXmlTag(
            statementTag,
            Ognl.createDefaultContext(rootObject) as OgnlContext
        )
        return sql.trimIndent() to warnings
    }

    private fun processXmlTag(tag: XmlTag, context: OgnlContext): String {
        return when (tag.name) {
            "include" -> processIncludeTag(tag, context)
            "bind" -> ""
            "if" -> processConditionalTag(tag, context)
            "foreach" -> processForeachTag(tag, context)
            "trim" -> processTrimTag(tag, context)
            "where" -> processWhereTag(tag, context)
            "set" -> processSetTag(tag, context)
            "choose" -> processChooseTag(tag, context)
            "when" -> processConditionalTag(tag, context)
            "otherwise" -> processChildTags(tag, context)
            else -> processChildTags(tag, context)
        }
    }

    private fun processIncludeTag(tag: XmlTag, context: OgnlContext): String {
        val refId = tag.getAttributeValue("refid") ?: return ""
        val includeParameters = mutableMapOf<String, String>()

        tag.findSubTags("property").forEach { property ->
            val name = property.getAttributeValue("name")
            val value = property.getAttributeValue("value")
            if (name != null && value != null) {
                includeParameters[name] = value
            }
        }

        val resolvedRefId = resolveVariables(refId, context, includeParameters)
        val sqlFragment = mapperFile.findSqlFragmentByRefId(resolvedRefId)

        return if (sqlFragment != null) {
            processXmlTag(sqlFragment, context)
        } else ""
    }

    private fun processConditionalTag(tag: XmlTag, context: OgnlContext): String {
        val test = tag.getAttributeValue("test") ?: return ""
        return if (getValueOrDefault(test, context, context.root, false).asBoolean()) {
            processChildTags(tag, context)
        } else ""
    }

    private fun processForeachTag(tag: XmlTag, context: OgnlContext): String {
        val collection = tag.getAttributeValue("collection") ?: return ""
        val item = tag.getAttributeValue("item") ?: "item"
        val index = tag.getAttributeValue("index") ?: "index"
        val open = tag.getAttributeValue("open") ?: ""
        val close = tag.getAttributeValue("close") ?: ""
        val separator = tag.getAttributeValue("separator") ?: ","

        val collectionValue = getValueOrDefault(collection, context, context.root, emptyList<Any>())

        val collectionList = when (collectionValue) {
            is List<*> -> collectionValue
            is Array<*> -> collectionValue.toList()
            is Set<*> -> collectionValue.toList()
            is Collection<*> -> collectionValue.toList()
            else -> return ""
        }

        val items = collectionList.mapIndexed { idx, value ->
            val originRoot = context.root
            try {
                context.root = ExtendedRootObject(context.root, mapOf(item to value, index to idx))
                processChildTags(tag, context)
            } finally {
                context.root = originRoot
            }
        }

        return open + items.joinToString(separator) + close
    }

    private fun processTrimTag(tag: XmlTag, context: OgnlContext): String {
        val content = processChildTags(tag, context).trim()
        if (content.isBlank()) return ""

        val prefix = tag.getAttributeValue("prefix") ?: ""
        val suffix = tag.getAttributeValue("suffix") ?: ""
        val prefixOverrides = parseOverrides(tag.getAttributeValue("prefixOverrides"))
        val suffixOverrides = parseOverrides(tag.getAttributeValue("suffixOverrides"))

        return applyTrim(
            content = content,
            prefix = prefix,
            suffix = suffix,
            prefixOverrides = prefixOverrides,
            suffixOverrides = suffixOverrides
        )
    }

    private fun processWhereTag(tag: XmlTag, context: OgnlContext): String {
        val content = processChildTags(tag, context).trim()
        if (content.isBlank()) return ""

        return applyTrim(
            content = content,
            prefix = "WHERE",
            suffix = "",
            prefixOverrides = listOf("AND ", "OR "),
            suffixOverrides = emptyList()
        )
    }

    private fun processSetTag(tag: XmlTag, context: OgnlContext): String {
        val content = processChildTags(tag, context).trim()
        if (content.isBlank()) return ""

        return applyTrim(
            content = content,
            prefix = "SET",
            suffix = "",
            prefixOverrides = emptyList(),
            suffixOverrides = listOf(",")
        )
    }

    private fun parseOverrides(attr: String?): List<String> {
        return attr?.split('|')?.map { it }?.filter { it.isNotEmpty() } ?: emptyList()
    }

    private fun applyTrim(
        content: String,
        prefix: String,
        suffix: String,
        prefixOverrides: List<String>,
        suffixOverrides: List<String>
    ): String {
        var working = content.trim()

        if (working.isBlank()) return ""

        if (prefixOverrides.isNotEmpty()) {
            var changed: Boolean
            do {
                changed = false
                for (token in prefixOverrides) {
                    val pattern = ("^\\s*" + Regex.escape(token)).toRegex(RegexOption.IGNORE_CASE)
                    val newContent = working.replaceFirst(pattern, "").trimStart()
                    if (newContent != working) {
                        working = newContent
                        changed = true
                        break
                    }
                }
            } while (changed && working.isNotBlank())
        }

        if (suffixOverrides.isNotEmpty()) {
            var changed: Boolean
            do {
                changed = false
                for (token in suffixOverrides) {
                    val pattern = (Regex.escape(token) + "\\s*$").toRegex(RegexOption.IGNORE_CASE)
                    val newContent = working.replaceFirst(pattern, "").trimEnd()
                    if (newContent != working) {
                        working = newContent
                        changed = true
                        break
                    }
                }
            } while (changed && working.isNotBlank())
        }

        if (working.isBlank()) return ""

        val withPrefix = if (prefix.isNotEmpty()) {
            "$prefix $working"
        } else working
        val withSuffix = if (suffix.isNotEmpty()) withPrefix + suffix else withPrefix
        return withSuffix
    }

    private fun processChooseTag(tag: XmlTag, context: OgnlContext): String {
        tag.subTags.forEach { child ->
            if (child.name == "when") {
                val test = child.getAttributeValue("test")
                if (test != null && getValueOrDefault(test, context, context.root, false).asBoolean()) {
                    return processChildTags(child, context)
                }
            }
        }

        return tag.subTags.find { it.name == "otherwise" }?.let {
            processChildTags(it, context)
        } ?: ""
    }

    private fun processChildTags(tag: XmlTag, context: OgnlContext): String {
        val builder = StringBuilder()
        var currentContext = context
        var currentRoot = context.root

        tag.value.children.forEach { child ->
            when (child) {
                is XmlTag -> {
                    if (child.name == "bind") {
                        val name = child.getAttributeValue("name")
                        val value = child.getAttributeValue("value")
                        if (name != null && value != null) {
                            val bindValue = getValueOrDefault(value, context, context.root, null)
                            currentRoot = ExtendedRootObject(currentRoot, mapOf(name to bindValue))
                            currentContext = Ognl.createDefaultContext(currentRoot) as OgnlContext
                        }
                    } else {
                        builder.append(processXmlTag(child, currentContext))
                    }
                }
                is XmlText -> {
                    val text = child.value
                    if (text.isNotBlank()) {
                        builder.append(replaceParameters(text, currentContext))
                    }
                }
                is XmlComment -> {
                    builder.append("/* ${child.commentText} */")
                }
                else -> {
                    val text = child.text
                    if (text.isNotBlank()) {
                        builder.append(replaceParameters(text, currentContext))
                    }
                }
            }
        }

        return builder.toString()
    }

    private fun resolveVariables(text: String, context: OgnlContext, includeParameters: Map<String, String>): String {
        var result = text
        val pattern = "\\$\\{([^}]+)}".toRegex()

        pattern.findAll(text).forEach { match ->
            val variableName = match.groupValues[1]
            val value = includeParameters[variableName]
                ?: getValueOrDefault(variableName, context, context.root, "").toString()
            result = result.replace(match.value, value)
        }

        return result
    }

    private fun replaceParameters(text: String, context: OgnlContext): String {
        var result = text

        result = "#\\{([^}]+)}".toRegex().replace(result) { match ->
            val parts = match.groupValues[1].trim().split(",").map(String::trim)
            val paramName = parts.first()
            val properties = parts.drop(1).associate {
                val keyValue = it.split("=")
                keyValue[0].trim() to keyValue.getOrNull(1)?.trim()
            }
            val value = getValueOrDefault(paramName, context, context.root, "").toString()
            when (value) {
                else -> "'$value'"
            }
        }

        result = "\\$\\{([^}]+)}".toRegex().replace(result) { match ->
            val paramName = match.groupValues[1]
            getValueOrDefault(paramName, context, context.root, "").toString()
        }

        return result
    }

    fun Any?.asBoolean(): Boolean {
        return when (this) {
            is Boolean -> this
            is Number -> this.toDouble() != 0.0
            is String -> this.isNotEmpty()
            is Collection<*> -> this.isNotEmpty()
            is Array<*> -> this.isNotEmpty()
            null -> false
            else -> true
        }
    }
}