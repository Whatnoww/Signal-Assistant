/* SPDX-License-Identifier: AGPL-3.0-only */
package org.thoughtcrime.securesms.gateway

import org.junit.Assert.*
import org.junit.Test
import org.signal.core.models.recipients.RecipientId
import org.thoughtcrime.securesms.database.model.Mention
import org.thoughtcrime.securesms.github.CommandDocument
import org.thoughtcrime.securesms.github.CommandReply
import org.thoughtcrime.securesms.github.CommandStyle
import org.thoughtcrime.securesms.github.CommandStyleRange

class GatewayConfigurationTest {
  private fun document(block: String = "", defaults: String = "") = CommandDocument.parse("""
    <commands><gateway><defaults>$defaults</defaults></gateway>
    <command><triggers><trigger>!groups</trigger></triggers><response><groups><category name="A">
    <group><groupid>source</groupid><description>Source</description><autoupdate>0</autoupdate><link>https://signal.group/#EXAMPLE</link><gateway>$block</gateway></group>
    </category></groups></response></command></commands>
  """.trimIndent())

  @Test fun `cleanup never treats an invalid targeted command as a group cleanup`() {
    val target = Mention(RecipientId.from(42), 9, 1)
    assertTrue(GatewayCommand.candidate("!blocklist cleanup"))
    assertFalse(GatewayCommand.replyCandidate("!blocklist cleanup"))
    assertEquals(GatewayCommand.BlocklistCleanup, GatewayCommand.parse("!blocklist cleanup", emptyList()))
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!blocklist cleanup", listOf(target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!blocklist cleanup @name", emptyList()) }
    assertTrue(GatewayCommand.candidate("!cleanup"))
    assertTrue(GatewayCommand.candidate("!cleanup \uFFFC"))
    assertFalse(GatewayCommand.candidate("!cleanupall"))
    assertEquals(GatewayCommand.Cleanup(null), GatewayCommand.parse("!cleanup", emptyList()))
    assertEquals(GatewayCommand.Cleanup(target.recipientId), GatewayCommand.parse("!cleanup \uFFFC", listOf(target)))
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!cleanup", listOf(target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!cleanup @name", emptyList()) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!cleanup \uFFFC", listOf(target, target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!cleanup \uFFFC all", listOf(target)) }
  }

  @Test fun `question accepts no arguments and resend requires a single final native mention`() {
    val prefix = "!gateway resend "
    val target = Mention(RecipientId.from(42), prefix.length, 1)
    assertTrue(GatewayCommand.candidate("!question"))
    assertEquals(GatewayCommand.Question, GatewayCommand.parse("!question", emptyList()))
    assertEquals(GatewayCommand.Resend(target), GatewayCommand.parse(prefix + "\uFFFC", listOf(target)))
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!question @someone", emptyList()) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse(prefix + "@someone", emptyList()) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse(prefix + "\uFFFC", listOf(target, target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse(prefix + "\uFFFC 1", listOf(target)) }
  }

  @Test fun `minimum response and isolation settings validate inherit and reset`() {
    val doc = document("<minresponsechars>40</minresponsechars><isolateusers>1</isolateusers>", "<minresponsechars>20</minresponsechars>")
    var config = GatewayConfiguration.parse(doc)
    assertEquals(40, config.groups.getValue("source").minimumResponseChars(config.defaults))
    assertTrue(config.groups.getValue("source").isolateUsers)
    GatewayConfiguration.set(doc, "source", "minresponsechars", null)
    config = GatewayConfiguration.parse(doc)
    assertEquals(20, config.groups.getValue("source").minimumResponseChars(config.defaults))
    GatewayConfiguration.set(doc, "source", "minresponsechars", "0")
    config = GatewayConfiguration.parse(doc)
    assertEquals(0, config.groups.getValue("source").minimumResponseChars(config.defaults))
    assertEquals(0, GatewayConfiguration.parse(document()).defaults.minResponseChars)
    listOf("-1", "4097", "999999999999", "yes", "").forEach { invalid ->
      assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document("<minresponsechars>$invalid</minresponsechars>")) }
      assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document(defaults = "<minresponsechars>$invalid</minresponsechars>")) }
    }
    assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document("<isolateusers>true</isolateusers>")) }
    assertEquals(GatewayCommand.Set("isolateusers", "1"), GatewayCommand.parse("!gateway isolateusers enable", emptyList()))
    assertEquals(GatewayCommand.Set("minresponsechars", "20"), GatewayCommand.parse("!gateway minresponsechars 20", emptyList()))
    assertEquals(GatewayCommand.Set("minresponsechars", null), GatewayCommand.parse("!gateway minresponsechars default", emptyList()))
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!gateway minresponsechars 4097", emptyList()) }
  }

  @Test fun `missing booleans are disabled and timing defaults are distinct`() {
    val config = GatewayConfiguration.parse(document())
    val group = config.groups.getValue("source")
    assertFalse(group.enabled); assertFalse(group.admin); assertFalse(group.deleteMedia)
    assertFalse(group.mentionAdmins); assertFalse(group.throttle)
    assertEquals(72L, config.defaults.reminderHours)
    assertEquals(96L, config.defaults.removalHours)
    assertEquals(96L, config.defaults.admissionHours)
    assertEquals(15L, config.defaults.dmScanMinutes)
    assertEquals(0L, config.defaults.groupScanMinutes)
    assertEquals(0L, config.defaults.contactScanMinutes)
    assertEquals(30L, config.defaults.joinPollSeconds)
  }

  @Test fun `contact card cooldown accepts only whole minutes and is independent of scan commands`() {
    fun defaults(value: String) = GatewayConfiguration.parse(document(defaults = "<scancooldowns><contactminutes>$value</contactminutes></scancooldowns>")).defaults
    for (minutes in listOf(0L, 1L, 5256000L)) {
      assertEquals(GatewayDefaults(contactScanMinutes = minutes), defaults(minutes.toString()))
    }
    for (invalid in listOf("-1", "5256001", "1.5", "9223372036854775808", "true", "")) {
      assertThrows(IllegalArgumentException::class.java) { defaults(invalid) }
    }
  }

  @Test fun `review mode defaults to one is source scoped and accepts only one or two`() {
    val doc = document("<groupid>room</groupid>")
    GatewayConfiguration.ensureRoom(doc, "room", "Room")
    assertEquals(GatewayCommand.Status, GatewayCommand.parse("!gateway help", emptyList()))
    assertEquals(GatewayMode.SOURCE_ADMINS, GatewayConfiguration.parse(doc).groups.getValue("source").mode)
    for (mode in listOf(GatewayMode.INCLUDE_ROOM_ADMINS, GatewayMode.SOURCE_ADMINS)) {
      val value = mode.number.toString()
      assertEquals(GatewayCommand.Set("mode", value), GatewayCommand.parse("!gateway mode $value", emptyList()))
      GatewayConfiguration.set(doc, "source", "mode", value)
      val config = GatewayConfiguration.parse(CommandDocument.parse(doc.toXml()))
      assertEquals(mode, config.groups.getValue("source").mode)
      assertEquals(GatewayMode.SOURCE_ADMINS, config.groups.getValue("room").mode)
    }
    for (invalid in listOf("", "0", "3", "-1", "02", "2.0", "default", "2 extra")) {
      assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!gateway mode $invalid", emptyList()) }
      assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document("<mode>$invalid</mode>")) }
    }
  }

  @Test fun `directory cooldown is global validates whole minutes and defaults to five`() {
    assertEquals(5L, GatewayConfiguration.parse(document()).defaults.groupReplyCooldownMinutes)
    assertEquals(5L, GatewayConfiguration.parse(CommandDocument.parse("<commands/>")).defaults.groupReplyCooldownMinutes)
    listOf(0L, 1L, 10L, 1440L).forEach { minutes ->
      assertEquals(minutes, GatewayConfiguration.parse(document(defaults = "<groupreplycooldownminutes>$minutes</groupreplycooldownminutes>")).defaults.groupReplyCooldownMinutes)
    }
    listOf("-1", "1441", "1.5", "9223372036854775808", "true", "").forEach { value ->
      assertThrows(IllegalArgumentException::class.java) {
        GatewayConfiguration.parse(document(defaults = "<groupreplycooldownminutes>$value</groupreplycooldownminutes>"))
      }
    }
    assertThrows(IllegalArgumentException::class.java) {
      GatewayConfiguration.set(document(), "source", "groupreplycooldownminutes", "1")
    }
  }

  @Test fun `administrator review periods default inherit override and reset independently of screening`() {
    val legacy = GatewayConfiguration.parse(document())
    assertEquals(12L, legacy.defaults.adminReminderHours)
    assertEquals(72L, legacy.defaults.autoDenyHours)
    val doc = document("<adminreminderhours>6</adminreminderhours><autodenyhours>48</autodenyhours>",
      "<adminreminderhours>24</adminreminderhours><autodenyhours>96</autodenyhours>")
    var config = GatewayConfiguration.parse(doc)
    var source = config.groups.getValue("source")
    assertEquals(6 * 3_600_000L, source.adminReminderMillis(config.defaults))
    assertEquals(48 * 3_600_000L, source.autoDenyMillis(config.defaults))
    GatewayConfiguration.set(doc, "source", "adminreminderhours", null)
    GatewayConfiguration.set(doc, "source", "autodenyhours", null)
    config = GatewayConfiguration.parse(doc)
    source = config.groups.getValue("source")
    assertNull(source.adminReminderHours)
    assertNull(source.autoDenyHours)
    assertEquals(24 * 3_600_000L, source.adminReminderMillis(config.defaults))
    assertEquals(96 * 3_600_000L, source.autoDenyMillis(config.defaults))
    assertEquals(72L, config.defaults.reminderHours)
    assertEquals(96L, config.defaults.removalHours)
    listOf("adminreminder", "autodeny").forEach { command ->
      assertEquals(GatewayCommand.Set("${command}hours", "24"), GatewayCommand.parse("!gateway $command 24", emptyList()))
      assertEquals(GatewayCommand.Set("${command}hours", null), GatewayCommand.parse("!gateway $command default", emptyList()))
    }
  }

  @Test fun `review periods reject invalid values and require the effective reminder before denial`() {
    listOf("adminreminder", "autodeny").forEach { command ->
      listOf("0", "-1", "1.5", "87601", "9223372036854775808", "yes", "").forEach { value ->
        assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!gateway $command $value", emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document("<${command}hours>$value</${command}hours>")) }
        assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document(defaults = "<${command}hours>$value</${command}hours>")) }
      }
    }
    listOf("<adminreminderhours>72</adminreminderhours>", "<autodenyhours>12</autodenyhours>",
      "<adminreminderhours>48</adminreminderhours><autodenyhours>24</autodenyhours>").forEach { invalid ->
      assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document(invalid)) }
      assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document(defaults = invalid)) }
    }
    assertThrows(IllegalArgumentException::class.java) {
      GatewayConfiguration.parse(document("<autodenyhours>24</autodenyhours>", "<adminreminderhours>36</adminreminderhours>"))
    }
  }

  @Test fun `join polling interval supports an explicit off switch and bounded seconds`() {
    listOf(0L, 15L, 30L, 60L, 3600L).forEach { seconds ->
      assertEquals(seconds, GatewayConfiguration.parse(document(defaults = "<joinpollseconds>$seconds</joinpollseconds>")).defaults.joinPollSeconds)
    }
    listOf("-1", "1", "14", "3601", "true", "").forEach { value ->
      assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document(defaults = "<joinpollseconds>$value</joinpollseconds>")) }
    }
  }

  @Test fun `same-group admin disabled suspends work without falling back to a cached admin-enabled policy`() {
    val suspended = GatewayConfiguration.parse(document("<enabled>1</enabled><groupid>source</groupid><admin>0</admin>"))
    assertTrue(suspended.isPaused(suspended.groups.getValue("source")))
    assertTrue(GatewayConfiguration.parse(document("<enabled>1</enabled><groupid>source</groupid><admin>1</admin>")).groups.getValue("source").enabled)
  }

  @Test fun `overrides can be reset without losing other XML or mixed text`() {
    val doc = document("<spamtext>Why?</spamtext><reminderhours>24</reminderhours><removalhours>120</removalhours>")
    GatewayConfiguration.set(doc, "source", "spamtext", "A & B < C 🔎")
    GatewayConfiguration.set(doc, "source", "reminderhours", null)
    val parsed = GatewayConfiguration.parse(doc).groups.getValue("source")
    assertNull(parsed.reminderHours)
    assertEquals(120L, parsed.removalHours)
    assertEquals("A & B < C 🔎", parsed.spamText)
    assertTrue(doc.toXml().contains("https://signal.group/#EXAMPLE"))
  }

  @Test fun `invalid booleans and nonordered grace periods fail validation`() {
    listOf("true", "", "2").forEach { bad -> assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document("<enabled>$bad</enabled>")) } }
    assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document("<reminderhours>96</reminderhours><removalhours>48</removalhours>")) }
    assertThrows(IllegalArgumentException::class.java) { GatewayConfiguration.parse(document("<admissionhours>0</admissionhours>")) }
  }

  @Test fun `Gateway updates indent source room and universal configuration with two spaces per level`() {
    val doc = document("<enabled>0</enabled><groupid>room</groupid>", "<spamtext>Default question</spamtext><scancooldowns><dmminutes>15</dmminutes><groupminutes>0</groupminutes></scancooldowns>")
    GatewayConfiguration.ensureRoom(doc, "room", "Review room")
    GatewayConfiguration.set(doc, "source", "spamtext", "A & B < C 🔎\nWhy would you join?")
    val before = GatewayConfiguration.parse(doc)
    val reply = doc.render("!groups") { org.thoughtcrime.securesms.github.CommandLinkState() }
    val saved = doc.toXml()
    assertTrue(saved.contains("\n  <gateway>\n    <defaults>\n      <spamtext>"))
    assertTrue(saved.contains("\n      <scancooldowns>\n        <dmminutes>15</dmminutes>\n"))
    assertTrue(saved.contains("\n    <privategroups>\n      <group>\n        <groupid>room</groupid>\n"))
    assertTrue(saved.contains("\n        <gateway>\n          <groupid>room</groupid>\n"))
    assertTrue(saved.contains("\n            <gateway>\n              <enabled>0</enabled>\n"))
    val restored = CommandDocument.parse(saved)
    assertEquals(before, GatewayConfiguration.parse(restored))
    assertEquals(reply, restored.render("!groups") { org.thoughtcrime.securesms.github.CommandLinkState() })
    assertEquals(saved, restored.toXml())
  }

  @Test fun `throttle pauses processing and does not need enabled destination policy`() {
    val doc = document("<enabled>1</enabled><groupid>room</groupid>")
    val root = doc.document.documentElement.direct("gateway")!!
    val privateGroups = doc.document.createElement("privategroups").also(root::appendChild)
    val room = doc.document.createElement("group").also(privateGroups::appendChild)
    val id = doc.document.createElement("groupid").also(room::appendChild); id.textContent = "room"
    val block = doc.document.createElement("gateway").also(room::appendChild)
    val throttle = doc.document.createElement("throttle").also(block::appendChild); throttle.textContent = "1"
    val config = GatewayConfiguration.parse(doc)
    assertTrue(config.isPaused(config.groups.getValue("source")))
    assertFalse(config.groups.getValue("room").publiclyListed)
  }

  @Test fun `legacy duplicate public entries do not gain Gateway behavior`() {
    val legacy = CommandDocument.parse("<commands><command><response><groups><group><groupid>x</groupid><description>A</description></group><group><groupid>x</groupid><description>B</description></group></groups></response></command></commands>")
    assertFalse(GatewayConfiguration.parse(legacy).configured)
    GatewayConfiguration.setPaused(legacy, true)
    assertTrue(GatewayConfiguration.parse(legacy).paused)
    GatewayConfiguration.setPaused(legacy, false)
    assertFalse(GatewayConfiguration.parse(legacy).paused)
  }

  @Test fun `silent groups remain ordinary enabled Gateway sources without public membership disclosure`() {
    val doc = document("<enabled>1</enabled><groupid>room</groupid><admin>1</admin>")
    val group = doc.document.getElementsByTagName("group").item(0) as org.w3c.dom.Element
    group.appendChild(doc.document.createElement("silent").also { it.textContent = "1" })
    val config = GatewayConfiguration.parse(doc)
    val source = config.groups.getValue("source")
    assertTrue(source.enabled)
    assertTrue(source.admin)
    assertEquals("room", source.destination)
    assertFalse(source.publiclyListed)
    assertFalse(config.isPaused(source))
    GatewayConfiguration.set(doc, "source", "mentionadmins", "1")
    assertTrue(GatewayConfiguration.parse(doc).groups.getValue("source").mentionAdmins)
    assertEquals("", doc.render("!groups") { error("Silent group must not publish a link") }!!.text)
  }

  @Test fun `native substitutions preserve UTF16 styles and escape no XML into templates`() {
    val base = CommandReply("🔎 {applicant}: {question}", listOf(CommandStyleRange(CommandStyle.BOLD, 3, 11)), emptyList())
    val target = RecipientId.from(4)
    val reply = gatewayReply(base, mapOf("applicant" to GatewayText("\uFFFC", listOf(Mention(target, 0, 1))), "question" to GatewayText("<b>A & B</b>")))
    assertEquals("🔎 \uFFFC: <b>A & B</b>", reply.text)
    assertEquals(Mention(target, 3, 1), reply.mentions.single())
    assertEquals(CommandStyleRange(CommandStyle.BOLD, 3, 1), reply.styles.single())
  }

  @Test fun `aci accepts only a single native mention covering the whole argument`() {
    val target = Mention(RecipientId.from(5), 5, 1)
    assertTrue(GatewayCommand.candidate("!aci \uFFFC"))
    assertFalse(GatewayCommand.candidate("!acids"))
    assertEquals(GatewayCommand.Aci(target), GatewayCommand.parse("!aci \uFFFC", listOf(target)))
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!aci @Alice", emptyList()) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!aci \uFFFC", listOf(target, target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!aci \uFFFC extra", listOf(target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!aci \uFFFC", listOf(Mention(target.recipientId, 0, 6))) }
  }

  @Test fun `blocklist add without a quote requires exactly one native mention covering the entire argument`() {
    val prefix = "!blocklist add "
    val target = Mention(RecipientId.from(5), prefix.length, 1)
    val input = "${prefix}\uFFFC"
    assertTrue(GatewayCommand.candidate(input))
    assertFalse(GatewayCommand.candidate("!blocklisted"))
    assertEquals(GatewayCommand.BlocklistAdd(target.recipientId, admin = false), GatewayCommand.parse(input, listOf(target)))
    val admin = Mention(target.recipientId, "!blocklist add admin ".length, 5)
    assertEquals(GatewayCommand.BlocklistAdd(admin.recipientId, admin = true), GatewayCommand.parse("!blocklist add admin Alice", listOf(admin)))
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!blocklist add admin @Alice", emptyList()) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!blocklist add admin \uFFFC", listOf(target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("${prefix}@Alice", emptyList()) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse(input, listOf(target, target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("$input extra", listOf(target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!blocklist remove \uFFFC", listOf(target)) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse(input, listOf(Mention(target.recipientId, 0, 1))) }
  }

  @Test fun `only four commands can target a quote and decision numbers must be positive and bounded`() {
    listOf("!cleanup", "!blocklist add", "!approve", "!approve 1", "!deny", "!deny ${Long.MAX_VALUE}").forEach {
      assertTrue(it, GatewayCommand.replyCandidate(it))
    }
    listOf("!cleanup ", "!cleanup @member", "!blocklist add admin", "!blocklist add @member", "!approve 0", "!approve 01",
      "!deny -1", "!deny 9223372036854775808", "!approve 1 2", "!deny\n1", "!aci", "!gateway resend", "!help").forEach {
      assertFalse(it, GatewayCommand.replyCandidate(it))
    }
  }

  @Test fun `argument parser uses native mention metadata and bounded positive numbers`() {
    val mention = Mention(RecipientId.from(5), 9, 5)
    val parsed = GatewayCommand.parse("!approve Alice 17", listOf(mention)) as GatewayCommand.Decide
    assertTrue(parsed.approve); assertEquals(17L, parsed.number)
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!approve Alice 17", emptyList()) }
    assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse("!approve Alice 0", listOf(mention)) }
    assertEquals(GatewayCommand.Admit(17), GatewayCommand.parse("!gateway admit 17", emptyList()))
    assertEquals(GatewayCommand.Admit(Long.MAX_VALUE), GatewayCommand.parse("!gateway admit ${Long.MAX_VALUE}", emptyList()))
    listOf("!gateway admit", "!gateway admit 0", "!gateway admit -1", "!gateway admit 9223372036854775808",
      "!gateway admit Alice 17", "!gateway admit 17 18", "!gateway admit abc").forEach {
      assertThrows(IllegalArgumentException::class.java) { GatewayCommand.parse(it, emptyList()) }
    }
    assertEquals(GatewayCommand.Set("reminderhours", null), GatewayCommand.parse("!gateway reminder default", emptyList()))
    assertEquals(GatewayCommand.Set("spamtext", "A & B\nwhy?"), GatewayCommand.parse("!gateway spamtext A & B\nwhy?", emptyList()))
  }
}
