/*
 * Whatnoww added file
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.github

import okio.ByteString.Companion.encodeUtf8
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.groups.v2.GroupInviteLinkUrl
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.SAXException
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** Text and styles are separate so future media attachments need not change command matching/rendering. */
internal data class CommandReply(val text: String, val styles: List<CommandStyleRange>, val linkUpdates: List<CommandLinkUpdate>, val mentions: List<Mention> = emptyList()) {
  fun contentHash(): String {
    val canonicalStyles = styles.sortedWith(compareBy({ it.start }, { it.length }, { it.style.name }))
      .joinToString(";") { "${it.style}:${it.start}:${it.length}" }
    // Preserve hashes in already queued jobs for replies that have no mentions.
    val canonicalMentions = if (mentions.isEmpty()) "" else "\u0000" + mentions.sortedBy { it.start }.joinToString(";") { "${it.recipientId}:${it.start}:${it.length}" }
    return "$text\u0000$canonicalStyles$canonicalMentions".encodeUtf8().sha256().hex()
  }
}
internal data class CommandStyleRange(val style: CommandStyle, val start: Int, val length: Int)
internal enum class CommandStyle {
  BOLD,
  ITALIC,
  STRIKETHROUGH,
  MONOSPACE,
  SPOILER
}
internal data class CommandGroup(val groupId: String, val description: String, val autoUpdate: Boolean, val link: String, val outdated: Boolean, val silent: Boolean = false)
internal data class CommandLinkState(val currentLink: String? = null, val outdated: Boolean? = null)
internal data class CommandLinkUpdate(val groupId: String, val previousLink: String, val link: String)

/** The XML is also retained as a DOM so publishing link changes preserves unrelated commands and tags. */
internal class CommandDocument private constructor(internal val document: Document) {
  companion object {
    fun parse(xml: String, factory: DocumentBuilderFactory = DocumentBuilderFactory.newInstance()): CommandDocument {
      // Android's DOM factory does not support the JAXP DTD-disabling feature flags.
      // Reject declarations before parsing, with a resolver as a second barrier to external reads.
      require(!xml.contains("<!DOCTYPE", ignoreCase = true)) { "DOCTYPE is not allowed in commands XML" }
      factory.isExpandEntityReferences = false
      val builder = factory.newDocumentBuilder().apply {
        setEntityResolver { _, _ -> throw SAXException("External entities are not allowed") }
      }
      val document = repairSurrogateReferences(xml).byteInputStream(Charsets.UTF_8).use { builder.parse(it) }
      require(document.documentElement.tagName == "commands") { "Expected <commands> root" }
      return CommandDocument(document)
    }

    fun isCommandCandidate(input: String?): Boolean = input != null && input.length in 2..64 &&
      (input.startsWith("!") || input.startsWith("#")) && input.last() != ' ' &&
      input.none { it.isISOControl() || (it.isWhitespace() && it != ' ') }

    // Android's Transformer can emit an emoji as two invalid surrogate references. Repair only
    // paired references, leaving literal CDATA, comments, processing instructions and escaped text alone.
    private fun repairSurrogateReferences(xml: String): String = SURROGATE_REFERENCES.replace(xml) { match ->
      fun value(reference: String): Int? = if (reference.startsWith('x')) reference.drop(1).toIntOrNull(16) else reference.toIntOrNull()
      val high = value(match.groupValues[1])
      val low = value(match.groupValues[2])
      if (high != null && high in 0xD800..0xDBFF && low != null && low in 0xDC00..0xDFFF) {
        String(Character.toChars(Character.toCodePoint(high.toChar(), low.toChar())))
      } else {
        match.value
      }
    }

    private val SURROGATE_REFERENCES = Regex("""<!\[CDATA\[[\s\S]*?]]>|<!--[\s\S]*?-->|<\?[\s\S]*?\?>|&#(x[0-9a-fA-F]+|[0-9]+);&#(x[0-9a-fA-F]+|[0-9]+);""")
    private val STRUCTURAL_TAGS = setOf(
      "commands", "command", "triggers", "groups", "category", "group",
      "gateway", "defaults", "scancooldowns", "privategroups", "responses", "message", "help", "section"
    )
    private val CATEGORY_NUMBER = Regex("-?[0-9]+")
  }

  fun render(input: String, resolve: (CommandGroup) -> CommandLinkState): CommandReply? {
    val (command, selection) = match(input) ?: return null
    val response = command.child("response") ?: return null
    val renderer = Renderer(resolve)
    if (selection == null) {
      renderer.renderChildren(response)
    } else {
      val category = selection.number.toIntOrNull()?.takeIf { it > 0 }?.let { selection.groups.publicCategories().getOrNull(it - 1) }
        ?: return CommandReply("That category is not available. Send ${selection.trigger} to see the available categories.", emptyList(), emptyList())
      renderer.renderCategory(category, showEmptyMessage = true)
    }
    val text = renderer.text.toString().trimEnd()
    val styles = renderer.styles.mapNotNull { range ->
      val length = minOf(range.length, text.length - range.start)
      if (length > 0) range.copy(length = length) else null
    }
    return CommandReply(text, styles, renderer.linkUpdates)
  }

  /** Directory aliases and numbered categories share one public-response allowance. */
  fun isGroupDirectoryCommand(input: String): Boolean =
    match(input)?.first?.child("response")?.descendants("groups")?.isNotEmpty() == true

  private fun match(input: String): Pair<Element, CategorySelection?>? {
    val commands = document.documentElement.children("command")
    val exact = commands.firstOrNull { command ->
      command.isCommandActive() && command.child("triggers")?.children("trigger")?.any { it.textContent == input } == true
    }
    if (exact != null) return exact to null
    return categorySelection(commands, input)?.let { it.command to it }
  }

  private data class CategorySelection(val command: Element, val groups: Element, val trigger: String, val number: String)

  /** Numbered categories are derived from the active command's current XML, including all aliases. */
  private fun categorySelection(commands: List<Element>, input: String): CategorySelection? {
    for (command in commands.filter { it.isCommandActive() }) {
      val groups = command.child("response")?.descendants("groups")?.singleOrNull { it.getAttribute("view") == "categories" } ?: continue
      for (trigger in command.child("triggers")?.children("trigger").orEmpty()) {
        val prefix = "${trigger.textContent} "
        if (input.startsWith(prefix)) {
          val number = input.removePrefix(prefix)
          if (CATEGORY_NUMBER.matches(number)) return CategorySelection(command, groups, trigger.textContent, number)
        }
      }
    }
    return null
  }

  /** Apply only changes whose ID, old link and opt-in still match the latest GitHub file. */
  fun applyLinkUpdates(updates: List<CommandLinkUpdate>): Boolean {
    var changed = false
    for (command in document.documentElement.children("command").filter { it.isCommandActive() }) {
      val groups = command.getElementsByTagName("group")
      for (i in 0 until groups.length) {
        val element = groups.item(i) as Element
        val group = element.asGroup()
        val update = updates.firstOrNull { it.groupId == group.groupId && it.previousLink == group.link }
        if (update != null && group.groupId != "0" && group.autoUpdate) {
          element.child("link")!!.textContent = update.link
          element.child("outdated")?.textContent = "0"
          changed = true
        }
      }
    }
    return changed
  }

  fun toXml(): String {
    // Format a copy so serialization never mutates the document being compared or edited.
    // Generic Transformer indentation would also insert visible newlines into mixed reply text.
    // Android's DOM cannot clone a Document node; import its children into a fresh document.
    val formatted = document.implementation.createDocument(null, null, null)
    for (i in 0 until document.childNodes.length) {
      formatted.appendChild(formatted.importNode(document.childNodes.item(i), true))
    }
    formatStructure(formatted.documentElement, depth = 0)
    val writer = StringWriter()
    TransformerFactory.newInstance().newTransformer().apply {
      setOutputProperty(OutputKeys.ENCODING, "UTF-8")
      setOutputProperty(OutputKeys.INDENT, "no")
    }.transform(DOMSource(formatted), StreamResult(writer))
    return repairSurrogateReferences(writer.toString()).trimEnd() + "\n"
  }

  private fun formatStructure(element: Element, depth: Int) {
    val children = (0 until element.childNodes.length).map { element.childNodes.item(it) }
    children.filterIsInstance<Element>().forEach { formatStructure(it, depth + 1) }
    if (element.tagName !in STRUCTURAL_TAGS || children.any { it.nodeType == Node.CDATA_SECTION_NODE || (it.nodeType == Node.TEXT_NODE && !it.nodeValue.isBlank()) }) return
    children.filter { it.nodeType == Node.TEXT_NODE }.forEach(element::removeChild)
    val content = children.filter { it.nodeType != Node.TEXT_NODE }
    content.forEach { element.insertBefore(element.ownerDocument.createTextNode("\n" + "  ".repeat(depth + 1)), it) }
    if (content.isNotEmpty()) element.appendChild(element.ownerDocument.createTextNode("\n" + "  ".repeat(depth)))
  }

  /** Includes disabled commands and every alias, so administration can always re-enable them. */
  fun setCommandsActive(trigger: String, enabled: Boolean): Int {
    val commands = document.documentElement.children("command").filter { command ->
      trigger == "all" || command.child("triggers")?.children("trigger")?.any { it.textContent == trigger } == true
    }
    if (commands.isEmpty()) throw AdminCommandException("No configured command matches $trigger.")
    commands.forEach { it.setValue("active", if (enabled) "1" else "0") }
    return commands.size
  }

  fun listedGroups(groupId: String): List<CommandGroup> = groupElements().map { it.asGroup() }.filter { it.groupId == groupId }

  fun enableGroupAutoUpdate(description: String, groupId: String, state: CommandLinkState) {
    val matches = groupElements().filter { it.value("description") == description }
    if (matches.isEmpty()) throw AdminCommandException("No listed group has the description: $description.")
    if (matches.size != 1) throw AdminCommandException("More than one listed group has that description; use a unique description.")
    matches.single().apply {
      setValue("groupid", groupId)
      setValue("autoupdate", "1")
      if (state.currentLink != null) {
        setValue("link", state.currentLink)
        setValue("outdated", "0")
      } else if (state.outdated == true) {
        setValue("outdated", "1")
      }
    }
  }

  fun disableGroupAutoUpdate(groupId: String): Int {
    val matches = groupElements().filter { it.value("groupid") == groupId }
    if (matches.isEmpty()) throw AdminCommandException("This group is not on the list. Enable autoupdate with its listed description first.")
    // Retain both the ID and link so later requests can still detect an outdated link.
    matches.forEach { it.setValue("autoupdate", "0") }
    return matches.size
  }

  fun createCategory(name: String) {
    val response = groupListResponse()
    if (response.descendants("category").any { it.getAttribute("name").trim() == name }) {
      throw AdminCommandException("Category $name already exists.")
    }
    val lists = response.descendants("groups")
    if (lists.size > 1) throw AdminCommandException("The !groups response has multiple group lists; use a single list before creating categories.")
    val list = lists.singleOrNull() ?: document.createElement("groups").also { response.appendChild(it) }
    list.appendChild(document.createElement("category").apply { setAttribute("name", name) })
  }

  /** Validate against the latest XML before resolving the current invite link. */
  fun validateGroupAddition(category: String, description: String, groupId: String) {
    val response = groupListResponse()
    requireCategory(response, category)
    val groups = response.descendants("group")
    if (groups.any { it.value("groupid") == groupId }) {
      throw AdminCommandException("This group is already listed. Use !admin group move <category> to move it.")
    }
    if (groups.any { it.value("description") == description }) {
      throw AdminCommandException("A listed group already has the description: $description. Choose a unique name.")
    }
  }

  fun addGroup(category: String, description: String, groupId: String, link: String) {
    validateGroupAddition(category, description, groupId)
    require(link.startsWith("https://signal.group/#")) { "Expected a Signal invite link" }
    val target = requireCategory(groupListResponse(), category)
    target.appendChild(document.createElement("group").apply {
      setValue("groupid", groupId)
      setValue("description", description)
      setValue("autoupdate", "1")
      setValue("link", link)
      setValue("outdated", "0")
    })
  }

  /** Move the existing node, including any extra metadata, to the end of the target category. */
  fun moveGroup(category: String, groupId: String): Boolean {
    val response = groupListResponse()
    val target = requireCategory(response, category)
    val matches = response.descendants("group").filter { it.matchesGroupForMove(groupId) }
    if (matches.isEmpty()) throw AdminCommandException("This group is not on the !groups list. Use !admin group add <category> <name> first.")
    if (matches.size != 1) throw AdminCommandException("This group has multiple entries in !groups; keep a single entry before moving it.")
    val group = matches.single()
    if (group.parentNode == target) return false
    target.appendChild(group)
    return true
  }

  /** Older directory entries can have a link but no saved ID. Moving them preserves their opt-in settings. */
  private fun Element.matchesGroupForMove(groupId: String): Boolean {
    val savedId = value("groupid")
    if (savedId.isNotEmpty() && savedId != "0") return savedId == groupId
    val invite = try {
      GroupInviteLinkUrl.fromUri(value("link")) ?: return false
    } catch (_: GroupInviteLinkUrl.InvalidGroupLinkException) {
      return false
    } catch (_: GroupInviteLinkUrl.UnknownGroupLinkVersionException) {
      return false
    }
    return GroupId.v2(invite.groupMasterKey).toString() == groupId
  }

  private fun groupListResponse(): Element {
    val commands = document.documentElement.children("command").filter { command ->
      command.child("triggers")?.children("trigger")?.any { it.textContent == "!groups" } == true
    }
    if (commands.size != 1) throw AdminCommandException("Configure exactly one command with the !groups trigger before managing categories.")
    return commands.single().child("response") ?: throw AdminCommandException("The !groups command has no response to hold categories.")
  }

  private fun requireCategory(response: Element, name: String): Element {
    val matches = response.descendants("category").filter { it.getAttribute("name").trim() == name }
    if (matches.isEmpty()) throw AdminCommandException("Category $name does not exist. Create it with !admin group category create $name.")
    if (matches.size != 1) throw AdminCommandException("More than one category is named $name; use unique category names.")
    return matches.single()
  }

  private fun groupElements(): List<Element> = document.documentElement.children("command").flatMap { command ->
    val groups = command.getElementsByTagName("group")
    (0 until groups.length).map { groups.item(it) as Element }
  }

  private class Renderer(val resolve: (CommandGroup) -> CommandLinkState) {
    val text = StringBuilder()
    val styles = mutableListOf<CommandStyleRange>()
    val linkUpdates = mutableListOf<CommandLinkUpdate>()

    fun renderChildren(parent: Node) {
      for (i in 0 until parent.childNodes.length) {
        val node = parent.childNodes.item(i)
        when (node.nodeType) {
          Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
            // Ignore XML indentation, while retaining spaces between inline tags and legacy CDATA.
            if (!node.nodeValue.isBlank() || !node.nodeValue.contains('\n')) text.append(node.nodeValue)
          }
          Node.ELEMENT_NODE -> renderElement(node as Element)
        }
      }
    }

    private fun renderElement(element: Element) {
      when (element.tagName) {
        "text" -> renderChildren(element)
        "b", "bold", "strong" -> styled(CommandStyle.BOLD) { renderChildren(element) }
        "i", "italic", "em" -> styled(CommandStyle.ITALIC) { renderChildren(element) }
        "s", "strikethrough" -> styled(CommandStyle.STRIKETHROUGH) { renderChildren(element) }
        "code", "mono" -> styled(CommandStyle.MONOSPACE) { renderChildren(element) }
        "spoiler" -> styled(CommandStyle.SPOILER) { renderChildren(element) }
        "br" -> text.append('\n')
        "p" -> {
          renderChildren(element)
          text.append("\n\n")
        }
        "groups" -> if (element.getAttribute("view") == "categories") renderCategoryIndex(element) else renderChildren(element)
        "category" -> renderCategory(element)
        "group" -> renderGroup(element)
        // Reserve <image> for a future media sender instead of silently dropping attachments.
        else -> error("Unsupported response tag: ${element.tagName}")
      }
    }

    private fun renderCategoryIndex(element: Element) {
      val categories = element.publicCategories()
      if (categories.isEmpty()) {
        text.append("No categories are available yet.")
        return
      }
      categories.forEachIndexed { index, category ->
        if (index > 0) text.append('\n')
        val count = category.publicGroups().size
        text.append(index + 1).append(". ").append(category.getAttribute("name").trim().removeSuffix(":"))
          .append(" (").append(count).append(if (count == 1) " group)" else " groups)")
      }
    }

    fun renderCategory(element: Element, showEmptyMessage: Boolean = false) {
      if (element.children("group").isNotEmpty() && element.publicGroups().isEmpty()) return
      styled(CommandStyle.BOLD) { text.append(element.getAttribute("name").trim().removeSuffix(":")).append(':') }
      text.append("\n\n")
      val groups = element.publicGroups()
      if (groups.isEmpty() && showEmptyMessage) text.append("No groups in this category yet.") else groups.forEach(::renderGroup)
    }

    private fun renderGroup(element: Element) {
      if (element.isSilentGroup()) return
      val group = element.asGroup()
      val state = resolve(group)
      val canUpdate = group.autoUpdate && group.groupId != "0" && state.currentLink != null
      val link = if (canUpdate) state.currentLink!! else group.link
      val outdated = if (canUpdate) false else state.outdated ?: group.outdated
      text.append(group.description.trim().removeSuffix(":"))
      if (outdated) text.append(" (outdated link)")
      text.append(":\n")
      styled(CommandStyle.ITALIC) { text.append(link) }
      text.append("\n\n")
      if (canUpdate && link != group.link) linkUpdates += CommandLinkUpdate(group.groupId, group.link, link)
    }

    private fun styled(style: CommandStyle, append: () -> Unit) {
      val start = text.length
      append()
      if (text.length > start) styles += CommandStyleRange(style, start, text.length - start)
    }
  }
}

private fun Element.children(tag: String): List<Element> = (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { it.tagName == tag }
private fun Element.child(tag: String): Element? = children(tag).firstOrNull()
private fun Element.descendants(tag: String): List<Element> {
  val elements = getElementsByTagName(tag)
  return (0 until elements.length).map { elements.item(it) as Element }
}
private fun Element.value(tag: String): String = child(tag)?.textContent?.trim().orEmpty()
private fun Element.setValue(tag: String, value: String) {
  val element = child(tag) ?: ownerDocument.createElement(tag).also { appendChild(it) }
  element.textContent = value
}
private fun Element.isCommandActive(): Boolean = (child("active")?.textContent?.trim() ?: "1") == "1"
internal fun Element.isSilentGroup(): Boolean {
  val flags = children("silent")
  require(flags.size <= 1) { "Group must have at most one silent setting" }
  val value = flags.singleOrNull()?.textContent?.trim() ?: return false
  require(value == "0" || value == "1") { "silent must be 0 or 1" }
  return value == "1"
}
private fun Element.publicGroups(): List<Element> = children("group").filterNot { it.isSilentGroup() }
private fun Element.publicCategories(): List<Element> = children("category").filter { it.children("group").isEmpty() || it.publicGroups().isNotEmpty() }
private fun Element.asGroup(): CommandGroup {
  val groupId = value("groupid").ifEmpty { "0" }
  val autoUpdate = value("autoupdate")
  require(autoUpdate == "0" || autoUpdate == "1") { "autoupdate must be 0 or 1" }
  val description = value("description")
  val link = value("link")
  val silent = isSilentGroup()
  require(description.isNotBlank() && (link.startsWith("https://signal.group/#") || silent && link.isEmpty())) { "Group requires a description and a Signal invite link (optional for silent groups)" }
  return CommandGroup(groupId, description, autoUpdate == "1", link, value("outdated") == "1", silent)
}
