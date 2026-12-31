/*
 * WiiM Speaker Link  (version 1.0)
 * Links WiiM / Audio Pro WiiM Edition speakers so a record can play in more rooms.
 *
 * Saving or refreshing only READS from the speaker.
 * linkTo and useLineIn refuse to run while anything is playing,
 * unless "Allow changes while music is playing" is turned on.
 * Unofficial: not affiliated with WiiM, Audio Pro or Hubitat.
 */

metadata {
    definition(name: "WiiM Speaker Link", namespace: "morganzw", author: "morganzw (written with Claude)", singleThreaded: true, importUrl: "https://raw.githubusercontent.com/morganzw/wiim-volume-hubitat-driver/speaker-link/wiim-speaker-link.groovy") {
        capability "Actuator"
        capability "AudioVolume"
        capability "Refresh"

        command "linkTo", [[name: "Leader IP address*", type: "STRING", description: "IP address of the WiiM Pro"]]
        command "unlink"
        command "useLineIn"

        attribute "linkRole", "string"
        attribute "playStatus", "string"
        attribute "input", "string"
        attribute "model", "string"
        attribute "lastResult", "string"
    }
    preferences {
        input name: "ipAddress", type: "text", title: "Speaker IP address", required: true
        input name: "allowInterrupt", type: "bool", title: "Allow changes while music is playing", defaultValue: false
        input name: "debugLogging", type: "bool", title: "Enable debug logging", defaultValue: false
    }
}

void installed() { log.info "${device.displayName} installed" }

void updated() {
    log.info "${device.displayName} settings updated"
    if (settings.ipAddress) refresh()
}

void refresh() {
    Map player = readJson(myIp(), "getPlayerStatus")
    if (player == null) { result("Can't read this speaker. Check its IP address."); return }
    publishPlayer(player)
    Map info = readJson(myIp(), "getStatusEx")
    if (info != null) {
        sendEvent(name: "model", value: (info.project ?: "unknown").toString())
        sendEvent(name: "linkRole", value: roleOf(info))
    }
    result("Read OK")
}

void linkTo(String leaderIp) {
    String leader = cleanIp(leaderIp)
    if (!leader || leader == myIp()) { result("Enter the WiiM Pro's IP address, not this speaker's."); return }

    Map me = readJson(myIp(), "getPlayerStatus")
    Map lead = readJson(leader, "getPlayerStatus")
    if (me == null || lead == null) {
        result("Not linked: can't read " + (me == null ? "this speaker" : "the leader at ${leader}"))
        return
    }
    if (blocked(me, "this speaker") || blocked(lead, "the leader")) return

    if (!send("ConnectMasterAp:JoinGroupMaster:eth${leader}:wifi0.0.0.0")) return
    result("Linking...")
    runIn(8, "checkLink", [data: [leader: leader, attempt: 1]])
}

void checkLink(Map data) {
    Map info = readJson(myIp(), "getStatusEx")
    if (info == null) { result("Can't confirm the link. Tap Refresh."); return }
    String role = roleOf(info)
    sendEvent(name: "linkRole", value: role)
    if (role == "linked") { result("Linked"); return }
    if ((data.attempt as Integer) >= 2) { result("Not linked: the speaker ignored both link commands."); return }

    Map me = readJson(myIp(), "getPlayerStatus")
    Map lead = readJson(data.leader.toString(), "getPlayerStatus")
    if (me == null || lead == null) { result("Not linked: lost contact with a speaker."); return }
    if (blocked(me, "this speaker") || blocked(lead, "the leader")) return

    String uuid = readJson(data.leader.toString(), "getStatusEx")?.uuid?.toString()?.trim()
    if (!uuid) { result("Not linked: couldn't read the leader's ID."); return }
    if (!send("multiroom:JoinGroup:IP=${data.leader}:uuid=${uuid}")) return
    result("Linking, second method...")
    runIn(8, "checkLink", [data: [leader: data.leader, attempt: 2]])
}

void unlink() {
    if (send("multiroom:Ungroup")) {
        result("Unlink sent")
        runIn(5, "refresh")
    }
}

void useLineIn() {
    Map me = readJson(myIp(), "getPlayerStatus")
    if (me == null) { result("Input not changed: can't read this speaker."); return }
    if (me.mode?.toString() == "40") { result("Already on Line In"); return }
    if (blocked(me, "this speaker")) return
    if (send("setPlayerCmd:switchmode:line-in")) {
        result("Line In sent")
        runIn(4, "refresh")
    }
}

void setVolume(volumeLevel) {
    Integer level = clamp(volumeLevel)
    if (send("setPlayerCmd:vol:${level}")) sendEvent(name: "volume", value: level, unit: "%")
}

void volumeUp()   { nudge(5) }
void volumeDown() { nudge(-5) }
void mute()   { if (send("setPlayerCmd:mute:1")) sendEvent(name: "mute", value: "muted") }
void unmute() { if (send("setPlayerCmd:mute:0")) sendEvent(name: "mute", value: "unmuted") }

private void nudge(Integer amount) {
    Map me = readJson(myIp(), "getPlayerStatus")
    if (me?.vol == null) { result("Volume not changed: can't read this speaker."); return }
    setVolume(clamp(me.vol) + amount)
}

private Boolean blocked(Map player, String who) {
    if (settings.allowInterrupt == true) return false
    String status = player.status?.toString()
    if (status in ["stop", "pause", "none", "idle"]) return false
    result("Nothing changed: ${who} is playing or in use (${status}).")
    return true
}

private void publishPlayer(Map p) {
    if (p.vol != null) sendEvent(name: "volume", value: clamp(p.vol), unit: "%")
    if (p.mute != null) sendEvent(name: "mute", value: p.mute.toString() == "1" ? "muted" : "unmuted")
    sendEvent(name: "playStatus", value: (p.status ?: "unknown").toString())
    Map names = ["0": "idle", "1": "airplay", "2": "dlna", "10": "wifi", "31": "spotify", "40": "line in", "41": "bluetooth", "43": "optical", "99": "following leader"]
    String mode = p.mode?.toString()
    sendEvent(name: "input", value: names[mode] ?: "mode ${mode}".toString())
}

private String roleOf(Map info) {
    String group = (info.group ?: "0").toString()
    if (group != "0" && info.master_uuid && info.master_uuid != info.uuid) return "linked"
    Map followers = readJson(myIp(), "multiroom:getSlaveList")
    Integer count = 0
    if (followers?.slave_list instanceof List) count = followers.slave_list.size()
    return count > 0 ? "leader of ${count}".toString() : "not linked"
}

private Map readJson(String ip, String command) {
    String body = request(ip, command)
    if (!body) return null
    try {
        def parsed = parseJson(body)
        return parsed instanceof Map ? parsed : null
    } catch (Exception e) {
        log.warn "${device.displayName}: ${command} gave an unexpected reply: ${body.take(80)}"
        return null
    }
}

private Boolean send(String command) {
    String body = request(myIp(), command)
    if (body == null) { result("Command failed: no answer from the speaker."); return false }
    if (body.toLowerCase().contains("unknown command") || body.trim().toLowerCase() == "failed") {
        result("The speaker rejected the command: ${body.take(40)}")
        return false
    }
    return true
}

private String request(String ip, String command) {
    if (!ip) return null
    String body = null
    try {
        httpGet([uri: "https://${ip}/httpapi.asp?command=${command}".toString(), ignoreSSLIssues: true, textParser: true, timeout: 10]) { resp ->
            def d = resp.data
            if (d instanceof String) body = d
            else if (d instanceof Map) body = groovy.json.JsonOutput.toJson(d)
            else if (d != null) body = d.text
            else body = ""
        }
        if (settings.debugLogging == true) log.debug "${device.displayName}: ${ip} ${command} -> ${body}"
    } catch (Exception e) {
        log.error "${device.displayName}: ${command} to ${ip} failed: ${e.message}"
        return null
    }
    return body
}

private void result(String text) {
    log.info "${device.displayName}: ${text}"
    sendEvent(name: "lastResult", value: text.toString())
}

private String myIp() { return cleanIp(settings.ipAddress) }

private String cleanIp(value) {
    return (value ?: "").toString().trim().replaceFirst("^https?://", "").replaceAll("/+\$", "")
}

private Integer clamp(value) {
    return Math.max(0, Math.min(100, new BigDecimal(value.toString()).intValue()))
}
