// Copyright (c) 2026 PJ
// SPDX-License-Identifier: MIT

/*
 Matter RVC with Service Area

 A Matter robot vacuum driver: the basic control of the built-in "Generic Matter RVC" driver
 plus room selection through the Matter 1.4 Service Area cluster (0x0150).

 Clusters used (IDs from the connectedhomeip cluster XML):
   RVC Run Mode 0x0054       SupportedModes 0x0000, CurrentMode 0x0001, ChangeToMode 0x00
   RVC Clean Mode 0x0055     same layout as Run Mode
   RVC Operational State 0x0061  OperationalState 0x0004, OperationalError 0x0005,
                                 Pause 0x00, Resume 0x03, GoHome 0x80
   Service Area 0x0150       SupportedAreas 0x0000, SupportedMaps 0x0001, SelectedAreas 0x0002,
                             CurrentArea 0x0003, Progress 0x0005; SelectAreas 0x00 and its
                             response 0x01
   Power Source 0x002F       BatPercentRemaining 0x000C (half-percent units)

 The hub hands a custom driver attribute values as raw Matter TLV hex. Its own
 matter.parseDescriptionAsMap() garbles lists of structures (SupportedAreas, SupportedModes),
 so this driver decodes the TLV itself (decodeTlv below).
 */

import groovy.json.JsonOutput
import groovy.transform.Field
import java.util.concurrent.ConcurrentHashMap

@Field static final String CODE_VERSION = '0.1.1'

// Cluster IDs
@Field static final int CL_POWER = 0x002F
@Field static final int CL_RUN_MODE = 0x0054
@Field static final int CL_CLEAN_MODE = 0x0055
@Field static final int CL_OP_STATE = 0x0061
@Field static final int CL_AREA = 0x0150

// Mode tags (ModeTagStruct.Value)
@Field static final int TAG_IDLE = 0x4000
@Field static final int TAG_CLEANING = 0x4001
@Field static final int TAG_MAPPING = 0x4002

@Field static final Map OP_STATES = [
    0x00: 'stopped', 0x01: 'running', 0x02: 'paused', 0x03: 'error',
    0x40: 'seeking charger', 0x41: 'charging', 0x42: 'docked', 0x43: 'emptying dust bin',
    0x44: 'cleaning mop', 0x45: 'filling water tank', 0x46: 'updating maps'
]

@Field static final Map OP_ERRORS = [
    0x00: 'none', 0x01: 'unable to start or resume', 0x02: 'unable to complete operation',
    0x03: 'command invalid in state', 0x40: 'failed to find charging dock', 0x41: 'stuck',
    0x42: 'dust bin missing', 0x43: 'dust bin full', 0x44: 'water tank empty',
    0x45: 'water tank missing', 0x46: 'water tank lid open', 0x47: 'mop cleaning pad missing',
    0x48: 'low battery', 0x49: 'cannot reach target area', 0x4A: 'dirty water tank full',
    0x4B: 'dirty water tank missing', 0x4C: 'wheels jammed', 0x4D: 'brush jammed',
    0x4E: 'navigation sensor obscured'
]

@Field static final Map SELECT_AREAS_STATUS = [0: 'success', 1: 'unsupported area', 2: 'invalid in mode', 3: 'invalid set']
@Field static final Map AREA_PROGRESS_STATUS = [0: 'pending', 1: 'operating', 2: 'skipped', 3: 'completed']
@Field static final Map RUN_MODE_STATUS = [
    0x00: 'success', 0x01: 'unsupported mode', 0x02: 'generic failure', 0x03: 'invalid in mode',
    0x40: 'cleaning in progress', 0x41: 'stuck', 0x42: 'dust bin missing', 0x43: 'dust bin full',
    0x44: 'water tank empty', 0x45: 'water tank missing', 0x46: 'water tank lid open',
    0x47: 'mop cleaning pad missing', 0x48: 'battery low'
]

// Seconds to wait for SelectAreasResponse before reading SelectedAreas back instead.
@Field static final int SELECT_TIMEOUT_S = 6

// The room clean waiting for the robot to confirm its selection, keyed by device id. In memory, not in state:
// every driver method saves the whole state when it ends, so a parse() overlapping the command could wipe it.
// A code push or reboot during the wait drops it, and the clean is not started.
@Field static final ConcurrentHashMap<String, Map> PENDING_CLEAN = new ConcurrentHashMap<>()

metadata {
    definition(name: 'Matter RVC with Service Area', namespace: 'iamtrep', author: 'pj',
               description: 'Matter robot vacuum with room selection (Service Area cluster)',
               importUrl: 'https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/drivers/matter/MatterRVC.groovy') {
        capability 'Actuator'
        capability 'Battery'
        capability 'Configuration'
        capability 'Initialize'
        capability 'Refresh'
        capability 'Switch'

        attribute 'operationalState', 'string'
        attribute 'operationalError', 'string'
        attribute 'runMode', 'string'
        attribute 'cleanMode', 'string'
        attribute 'supportedAreas', 'string'
        attribute 'roomsByMap', 'string'
        attribute 'selectedAreas', 'string'
        attribute 'currentArea', 'string'
        attribute 'progress', 'string'
        attribute 'lastError', 'string'

        command 'startCleaning'
        command 'cleanAreas', [[name: 'areas', type: 'STRING', description: 'Room names or area IDs, comma-separated']]
        command 'pause'
        command 'resume'
        command 'returnToDock'
        command 'setCleanMode', [[name: 'mode', type: 'STRING', description: 'Clean mode name, e.g. "Auto, Vacuum Only"']]
        command 'start'
        command 'stop'

        fingerprint endpointId: '01', inClusters: '0003,001D,002F,0054,0055,0061,0150', outClusters: '',
                    model: 'Roborock Robotic Vacuum Cleaner', manufacturer: 'Roborock', controllerType: 'MAT'
    }

    preferences {
        input name: 'txtEnable', type: 'bool', title: 'Enable descriptionText logging', defaultValue: true
        input name: 'debugEnable', type: 'bool', title: 'Enable debug logging', defaultValue: false, submitOnChange: true
        if (debugEnable) {
            input name: 'traceEnable', type: 'bool', title: 'Enable trace logging', defaultValue: false
        }
    }
}

// ── Lifecycle ─────────────────────────────────────────────────────────

void installed() {
    logCfg 'installed'
    configure()
}

void uninstalled() { PENDING_CLEAN.remove(device.id.toString()) }

void updated() {
    logCfg 'preferences saved'
    recordVersion()
    unschedule('logsOff')
    if (debugEnable || traceEnable) runIn(1800, 'logsOff')
}

// Hub boot: the subscription is renewed so pushed reports keep arriving.
void initialize() {
    recordVersion()
    sendCommands([subscribeCmd()])
}

void configure() {
    state.version = CODE_VERSION
    state.remove('pendingClean')   // where earlier versions kept it
    if (debugEnable || traceEnable) runIn(1800, 'logsOff')
    logCfg 'reading attributes and subscribing'
    sendCommands([readAllCmd(), subscribeCmd()])
}

void refresh() {
    recordVersion()
    sendCommands([readAllCmd()])
}

// configure() records the version once it has re-read and re-subscribed.
private void recordVersion() {
    if (state.version == CODE_VERSION) return
    logVer "New version: ${CODE_VERSION} (was: ${state.version}); reconfiguring"
    runIn(2, 'configure', [misfire: 'ignore'])
}

// ── Commands ──────────────────────────────────────────────────────────

void on() { startCleaning() }
void off() { returnToDock() }
void start() { startCleaning() }

// Full clean: an empty SelectAreas list means "no restriction", then Run Mode → Cleaning.
void startCleaning() {
    logCmd 'start full clean'
    selectAreasThenClean([], 'full clean')
}

void cleanAreas(String areas) {
    if (!areas?.trim()) { startCleaning(); return }
    List<Map> supported = state.areas ?: []
    if (!supported) {
        raiseError('room list not loaded yet; run Refresh and try again')
        return
    }
    List<Long> ids = []
    List<String> unknown = []
    areas.split(',').collect { it.trim() }.findAll { it }.each { String token ->
        Map hit = supported.find { foldName(it.name) == foldName(token) }
        if (!hit && token.isLong()) hit = supported.find { (it.id as Long) == token.toLong() }
        if (hit) { if (!ids.contains(hit.id as Long)) ids << (hit.id as Long) }
        else unknown << token
    }
    if (unknown) {
        raiseError("unknown room(s): ${unknown.join(', ')}; known: ${supported*.name.join(', ')}${emptyMapsNote(state.maps, supported)}")
        return
    }
    String names = ids.collect { areaName(it) }.join(', ')
    logCmd "clean ${names}"
    selectAreasThenClean(ids, names)
}

void pause() {
    logCmd 'pause'
    sendCommands([invokeCmd(CL_OP_STATE, 0x00)])
}

void resume() {
    logCmd 'resume'
    sendCommands([invokeCmd(CL_OP_STATE, 0x03)])
}

// GoHome (0x80) is optional in the spec; without it, Run Mode → Idle docks most robots.
void returnToDock() {
    List<Integer> accepted = state.opAcceptedCmds ?: []
    if (accepted && !accepted.contains(0x80)) {
        logCmd 'return to dock (no GoHome command; switching to Idle mode)'
        Integer idle = modeByTag(state.runModes, TAG_IDLE)
        if (idle != null) sendCommands([changeModeCmd(CL_RUN_MODE, idle)])
        return
    }
    logCmd 'return to dock'
    sendCommands([invokeCmd(CL_OP_STATE, 0x80)])
}

// Stop is deprecated in RVC Operational State; Idle run mode is the spec's way to stop.
void stop() {
    Integer idle = modeByTag(state.runModes, TAG_IDLE)
    if (idle == null) { raiseError('no Idle run mode known; run Refresh'); return }
    logCmd 'stop'
    sendCommands([changeModeCmd(CL_RUN_MODE, idle)])
}

void setCleanMode(String name) {
    List<Map> modes = state.cleanModes ?: []
    Map hit = modes.find { foldName(it.label) == foldName(name) }
    if (!hit) {
        raiseError("unknown clean mode '${name}'; known: ${modes*.label.join(' | ')}")
        return
    }
    logCmd "set clean mode ${hit.label}"
    sendCommands([changeModeCmd(CL_CLEAN_MODE, hit.mode as Integer)])
}

// SelectAreas, then ChangeToMode(Cleaning) once the robot accepts the selection.
// The run waits in PENDING_CLEAN until SelectAreasResponse (or a read-back of
// SelectedAreas, if no response is seen) confirms the selection.
private void selectAreasThenClean(List<Long> ids, String label) {
    if (modeByTag(state.runModes, TAG_CLEANING) == null) {
        raiseError('no Cleaning run mode known; run Refresh')
        return
    }
    PENDING_CLEAN.put(device.id.toString(), [ids: ids, label: label, at: now(), readBack: false])
    sendCommands([selectAreasCmd(ids)])
    runIn(SELECT_TIMEOUT_S, 'selectAreasTimeout')
}

void selectAreasTimeout() {
    String key = device.id.toString()
    Map p = PENDING_CLEAN.get(key)
    if (!p) return
    if (!p.readBack) {
        // replace() fails when the selection was confirmed or replaced meanwhile.
        if (!PENDING_CLEAN.replace(key, p, p + [readBack: true])) return
        logSched 'no SelectAreasResponse seen; reading SelectedAreas back'
        sendCommands([matter.readAttributes([matter.attributePath(ep(), CL_AREA, 0x0002)])])
        runIn(SELECT_TIMEOUT_S, 'selectAreasTimeout')
        return
    }
    if (!PENDING_CLEAN.remove(key, p)) return
    raiseError("robot did not confirm the room selection for ${p.label}; not started")
}

private void startPendingClean(Map p, String how) {
    // Only the caller that removes the selection starts the clean.
    if (!p || !PENDING_CLEAN.remove(device.id.toString(), p)) return
    unschedule('selectAreasTimeout')
    // A selection older than both timeouts lost its timeout job; starting it now would surprise
    // (ARCHITECTURE.md, Shared hub resources, rule 4).
    if (pendingExpired(p.at as Long, now())) {
        raiseError("robot did not confirm the room selection for ${p.label} in time; not started")
        return
    }
    Integer cleaning = modeByTag(state.runModes, TAG_CLEANING)
    if (cleaning == null) {
        raiseError("no Cleaning run mode known any more; ${p.label} not started")
        return
    }
    logDebug "selection confirmed (${how}); starting ${p.label}"
    sendCommands([changeModeCmd(CL_RUN_MODE, cleaning)])
}

// The selection waits at most two timeouts (the response, then a read-back); a minute more allows a late job.
static boolean pendingExpired(Long at, long nowMs) {
    return at == null || nowMs - at > 2000L * SELECT_TIMEOUT_S + 60000L
}

// ── Matter command builders ───────────────────────────────────────────

private Integer ep() { Integer.parseInt(device.endpointId ?: '01', 16) }

private String readAllCmd() {
    List<Map<String, String>> paths = []
    [0x0000, 0x0001].each { paths << matter.attributePath(ep(), CL_RUN_MODE, it) }
    [0x0000, 0x0001].each { paths << matter.attributePath(ep(), CL_CLEAN_MODE, it) }
    [0x0004, 0x0005, 0xFFF9].each { paths << matter.attributePath(ep(), CL_OP_STATE, it) }
    [0x0000, 0x0001, 0x0002, 0xFFFB].each { paths << matter.attributePath(ep(), CL_AREA, it) }
    // CurrentArea and Progress are optional; read them only when the robot lists them.
    areaOptionalAttrs().each { paths << matter.attributePath(ep(), CL_AREA, it) }
    paths << matter.attributePath(ep(), CL_POWER, 0x000C)
    return matter.readAttributes(paths)
}

private String subscribeCmd() {
    List<Map<String, String>> paths = []
    [0x0000, 0x0001].each { paths << matter.attributePath(ep(), CL_RUN_MODE, it) }
    [0x0000, 0x0001].each { paths << matter.attributePath(ep(), CL_CLEAN_MODE, it) }
    [0x0004, 0x0005].each { paths << matter.attributePath(ep(), CL_OP_STATE, it) }
    [0x0000, 0x0001, 0x0002].each { paths << matter.attributePath(ep(), CL_AREA, it) }
    areaOptionalAttrs().each { paths << matter.attributePath(ep(), CL_AREA, it) }
    paths << matter.attributePath(ep(), CL_POWER, 0x000C)
    return matter.cleanSubscribe(0, 0xFFFF, paths)
}

private List<Integer> areaOptionalAttrs() {
    List<Integer> listed = state.areaAttrs ?: []
    return [0x0003, 0x0004, 0x0005].findAll { listed.contains(it) }
}

// Command with no fields: the payload is an empty structure (0x15 0x18).
private String invokeCmd(int cluster, int cmd) {
    return matter.invoke(ep(), cluster, cmd, 0, '1518')
}

// ChangeToMode: { 0: NewMode uint8 }
private String changeModeCmd(int cluster, Integer mode) {
    return matter.invoke(ep(), cluster, 0x00, 0, [matter.cmdField(0x04, 0x00, hexByte(mode))])
}

// SelectAreas: { 0: NewAreas array of uint32 }, encoded by hand because cmdField has no
// array form: 15 (struct) 36 00 (array, context tag 0) 06 <LE uint32>... 18 (end) 18 (end)
private String selectAreasCmd(List<Long> ids) {
    StringBuilder sb = new StringBuilder('153600')
    ids.each { Long id -> sb << '06' << leHex(id, 4) }
    sb << '1818'
    return matter.invoke(ep(), CL_AREA, 0x00, 0, sb.toString())
}

private void sendCommands(List<String> cmds) {
    cmds.findAll { it }.each { String c ->
        logTrace "send ${c}"
        sendHubCommand(new hubitat.device.HubAction(c, hubitat.device.Protocol.MATTER))
    }
}

// ── Parse ─────────────────────────────────────────────────────────────

void parse(String description) {
    logTrace "raw ${description}"
    if (description.startsWith('read attr')) {
        def m = description =~ /endpoint: (\w+), cluster: (\w+), attrId: (\w+), value: (\w*)/
        if (!m.find()) { logDebug "unparsed report: ${description}"; return }
        int cluster = Integer.parseInt(m.group(2), 16)
        int attr = Integer.parseInt(m.group(3), 16)
        def value
        try {
            value = decodeTlv(m.group(4))
        } catch (e) {
            logWarn "TLV decode failed for ${m.group(2)}/${m.group(3)}: ${e} (${m.group(4)})"
            return
        }
        logRx "${m.group(2)}/${m.group(3)} = ${value}"
        handleAttribute(cluster, attr, value)
    } else if (description.startsWith('invoke resp')) {
        handleInvokeResponse(description)
    } else {
        logDebug "unhandled: ${description}"
    }
}

private void handleAttribute(int cluster, int attr, value) {
    switch (cluster) {
        case CL_RUN_MODE: handleModeCluster(true, attr, value); break
        case CL_CLEAN_MODE: handleModeCluster(false, attr, value); break
        case CL_OP_STATE: handleOpState(attr, value); break
        case CL_AREA: handleArea(attr, value); break
        case CL_POWER:
            if (attr == 0x000C && value != null) {
                int pct = Math.round((value as Integer) / 2.0) as int
                emit('battery', pct, "battery is ${pct}%", '%')
            }
            break
    }
}

private void handleModeCluster(boolean run, int attr, value) {
    String key = run ? 'runModes' : 'cleanModes'
    if (attr == 0x0000 && value instanceof List) {
        // ModeOptionStruct { 0: Label, 1: Mode, 2: ModeTags [ { 0: MfgCode?, 1: Value } ] }
        state[key] = value.collect { Map s ->
            [label: s[0], mode: s[1], tags: (s[2] ?: []).collect { it[1] }]
        }
        if (run) refreshRunMode()
        else if (state.cleanModeId != null) emitCleanMode()
    } else if (attr == 0x0001 && value != null) {
        if (run) { state.runModeId = value; refreshRunMode() }
        else { state.cleanModeId = value; emitCleanMode() }
    }
}

private void refreshRunMode() {
    Map m = (state.runModes ?: []).find { it.mode == state.runModeId }
    if (!m) return
    emit('runMode', m.label, "run mode is ${m.label}")
    boolean active = m.tags.contains(TAG_CLEANING) || m.tags.contains(TAG_MAPPING)
    emit('switch', active ? 'on' : 'off', "switch is ${active ? 'on' : 'off'}")
}

private void emitCleanMode() {
    Map m = (state.cleanModes ?: []).find { it.mode == state.cleanModeId }
    if (m) emit('cleanMode', m.label, "clean mode is ${m.label}")
}

private void handleOpState(int attr, value) {
    if (attr == 0x0004 && value != null) {
        String s = OP_STATES[value as Integer] ?: "unknown (0x${hexByte(value as Integer)})"
        emit('operationalState', s, "operational state is ${s}")
    } else if (attr == 0x0005 && value instanceof Map) {
        // ErrorStateStruct { 0: ErrorStateID, 1: ErrorStateLabel?, 2: ErrorStateDetails? }
        Integer id = value[0] as Integer
        String s = OP_ERRORS[id] ?: (value[1] ?: "unknown (0x${hexByte(id)})")
        if (value[2]) s += " (${value[2]})"
        emit('operationalError', s, "operational error is ${s}")
    } else if (attr == 0xFFF9 && value instanceof List) {
        state.opAcceptedCmds = value
    }
}

private void handleArea(int attr, value) {
    switch (attr) {
        case 0x0000:
            if (!(value instanceof List)) break
            // AreaStruct { 0: AreaID, 1: MapID?, 2: AreaInfo { 0: LocationInfo? { 0: LocationName,
            //   1: FloorNumber?, 2: AreaType? }, 1: LandmarkInfo? { 0: LandmarkTag, 1: RelativePositionTag? } } }
            state.areas = value.collect { Map a ->
                Map info = a[2] ?: [:]
                String name = info[0]?.getAt(0)
                if (!name) name = info[1] != null ? "Landmark ${info[1][0]}" : "Area ${a[0]}"
                [id: a[0], name: name, mapId: a[1]]
            }
            emitAreas()
            if (state.selectedIds != null) emitSelected()
            break
        case 0x0001:
            if (value instanceof List) {
                state.maps = value.collect { Map mp -> [id: mp[0], name: mp[1]] }
                emitAreas()
            }
            break
        case 0x0002:
            List ids = (value instanceof List) ? value : []
            state.selectedIds = ids
            emitSelected()
            // The hub does not pass invoke responses to the driver, so SelectAreasResponse never
            // arrives: the pushed (or read-back) SelectedAreas report is the confirmation.
            Map p = PENDING_CLEAN.get(device.id.toString())
            if (p && (p.ids as List).collect { it as Long }.sort() == ids.collect { it as Long }.sort()) {
                startPendingClean(p, p.readBack ? 'SelectedAreas read-back' : 'SelectedAreas report')
            }
            break
        case 0x0003:
            String cur = value == null ? 'none' : areaName(value as Long)
            emit('currentArea', cur, "current area is ${cur}")
            break
        case 0x0005:
            if (value instanceof List) {
                // ProgressStruct { 0: AreaID, 1: Status, 2: TotalOperationalTime?, 3: EstimatedTime? }
                List prog = value.collect { Map p ->
                    [area: areaName(p[0] as Long), status: AREA_PROGRESS_STATUS[p[1] as Integer] ?: p[1],
                     totalTime: p[2], estimatedTime: p[3]]
                }
                emit('progress', JsonOutput.toJson(prog), null)
            }
            break
        case 0xFFFB:
            if (value instanceof List) {
                List<Integer> before = areaOptionalAttrs()
                state.areaAttrs = value
                // configure() subscribes before this list first arrives: add CurrentArea and Progress once listed.
                if (!before.containsAll(areaOptionalAttrs())) sendCommands([subscribeCmd()])
            }
            break
    }
}

private void emitAreas() {
    // Keyed by string: decoded IDs are Long, IDs read back from state are Integer.
    Map mapNames = (state.maps ?: []).collectEntries { [(it.id as String): it.name] }
    List out = (state.areas ?: []).collect { Map a ->
        Map e = [id: a.id, name: a.name, mapId: a.mapId]
        if (mapNames[a.mapId as String]) e.mapName = mapNames[a.mapId as String]
        e
    }
    emit('supportedAreas', JsonOutput.toJson(out), null)
    emit('roomsByMap', roomsByMapText(state.maps, state.areas), null)
}

// A robot may list several maps but publish the rooms of one only, and not say which map is loaded.
static List<Map> mapsWithoutRooms(List maps, List areas) {
    return (maps ?: []).findAll { m -> !(areas ?: []).any { it.mapId?.toString() == m.id?.toString() } }
}

static String roomsByMapText(List maps, List areas) {
    if (!maps) return (areas ?: [])*.name.join(', ') ?: 'no rooms published'
    return maps.collect { m ->
        String rooms = (areas ?: []).findAll { it.mapId?.toString() == m.id?.toString() }*.name.join(', ')
        "${m.name}: ${rooms ?: 'no rooms published'}"
    }.join('; ')
}

static String emptyMapsNote(List maps, List areas) {
    List<Map> empty = mapsWithoutRooms(maps, areas)
    return empty ? "; the robot publishes no rooms for ${empty*.name.join(', ')}" : ''
}

private void emitSelected() {
    List ids = state.selectedIds ?: []
    String s = ids ? ids.collect { areaName(it as Long) }.join(', ') : 'all'
    emit('selectedAreas', s, "selected areas: ${s}")
}

// Invoke responses: SelectAreasResponse (0x0150/0x01), ChangeToModeResponse (0x0054 or
// 0x0055/0x01), OperationalCommandResponse (0x0061/0x04). The description's TLV payload is
// decoded with the same decoder as attribute values.
private void handleInvokeResponse(String description) {
    logDebug "invoke response: ${description}"
    Map d
    try {
        d = matter.parseDescriptionAsMap(description)
    } catch (e) {
        logWarn "could not parse invoke response: ${e} (${description})"
        return
    }
    Integer cluster = d.clusterInt as Integer
    Integer cmd = d.commandInt as Integer
    Map fields = [:]
    def raw = (description =~ /value: (\w+)/)
    if (raw.find()) {
        try { def v = decodeTlv(raw.group(1)); if (v instanceof Map) fields = v } catch (ignored) { }
    }
    if (!fields && d.values instanceof Map) {
        // Hub TLV map: tag → [type, value (byte-swapped hex)]
        d.values.each { k, v -> fields[(k as Integer)] = v?.value != null ? Integer.parseInt(v.value as String, 16) : null }
    }
    Integer status = fields[0] instanceof Number ? fields[0] as Integer : null
    String text = fields[1] instanceof String ? fields[1] : null
    if (cluster == CL_AREA && cmd == 0x01) {
        String s = SELECT_AREAS_STATUS[status] ?: "status ${status}"
        if (status == 0) {
            startPendingClean(PENDING_CLEAN.get(device.id.toString()), 'SelectAreasResponse')
        } else {
            Map p = PENDING_CLEAN.remove(device.id.toString())
            unschedule('selectAreasTimeout')
            raiseError("room selection${p ? " for ${p.label}" : ''} refused: ${s}${text ? " (${text})" : ''}")
        }
    } else if ((cluster == CL_RUN_MODE || cluster == CL_CLEAN_MODE) && cmd == 0x01) {
        if (status != 0) {
            String which = cluster == CL_RUN_MODE ? 'run' : 'clean'
            raiseError("${which} mode change refused: ${RUN_MODE_STATUS[status] ?: "status ${status}"}${text ? " (${text})" : ''}")
        }
    } else if (cluster == CL_OP_STATE && cmd == 0x04) {
        // { 0: CommandResponseState ErrorStateStruct }
        def err = fields[0]
        Integer id = err instanceof Map ? err[0] as Integer : null
        if (id) raiseError("command refused: ${OP_ERRORS[id] ?: "error 0x${hexByte(id)}"}")
    }
}

// ── Matter TLV decoder ────────────────────────────────────────────────
// Decodes one TLV element from hex. Structures become Map<Integer tag, value>, arrays and lists
// become List, integers become Long (or Integer for small unsigned), strings String, null null.

private decodeTlv(String hex) {
    if (!hex) return null
    byte[] b = hubitat.helper.HexUtils.hexStringToByteArray(hex)
    return tlvElement(b, [0])[1]
}

// Returns [tag, value]; pos[0] advances past the element. Value 'END' marks an end-of-container.
private List tlvElement(byte[] b, List<Integer> pos) {
    int c = b[pos[0]] & 0xFF
    pos[0] += 1
    int tagCtl = c >> 5
    int type = c & 0x1F
    Integer tag = null
    switch (tagCtl) {
        case 1: tag = b[pos[0]] & 0xFF; pos[0] += 1; break
        case 2: case 4: tag = (int) leUnsigned(b, pos[0], 2); pos[0] += 2; break
        case 3: case 5: tag = (int) leUnsigned(b, pos[0], 4); pos[0] += 4; break
        case 6: pos[0] += 6; break
        case 7: pos[0] += 8; break
    }
    if (type == 0x18) return [tag, 'END']
    if (type <= 0x07) {
        int n = 1 << (type & 0x03)
        long v = leUnsigned(b, pos[0], n)
        if (type < 0x04 && n < 8 && (v & (1L << (n * 8 - 1)))) v -= (1L << (n * 8))  // signed
        pos[0] += n
        return [tag, (type >= 0x04 && n <= 2) ? (int) v : v]
    }
    if (type == 0x08 || type == 0x09) return [tag, type == 0x09]
    if (type == 0x0A) { pos[0] += 4; return [tag, null] }   // float: not used here
    if (type == 0x0B) { pos[0] += 8; return [tag, null] }   // double: not used here
    if (type >= 0x0C && type <= 0x13) {
        int lenBytes = 1 << (type & 0x03)
        int len = (int) leUnsigned(b, pos[0], lenBytes)
        pos[0] += lenBytes
        byte[] s = new byte[len]
        for (int i = 0; i < len; i++) s[i] = b[pos[0] + i]
        pos[0] += len
        return [tag, type <= 0x0F ? new String(s, 'UTF-8') : hubitat.helper.HexUtils.byteArrayToHexString(s)]
    }
    if (type == 0x14) return [tag, null]
    if (type == 0x15) {
        Map m = [:]
        while (true) {
            List e = tlvElement(b, pos)
            if (e[1] == 'END') break
            m[e[0]] = e[1]
        }
        return [tag, m]
    }
    if (type == 0x16 || type == 0x17) {
        List l = []
        while (true) {
            List e = tlvElement(b, pos)
            if (e[1] == 'END') break
            l << e[1]
        }
        return [tag, l]
    }
    throw new IllegalArgumentException("unknown TLV type 0x${Integer.toHexString(type)}")
}

private static long leUnsigned(byte[] b, int off, int n) {
    long v = 0
    for (int i = n - 1; i >= 0; i--) v = (v << 8) | (b[off + i] & 0xFF)
    return v
}

// ── Helpers ───────────────────────────────────────────────────────────

private static String hexByte(Integer v) { String.format('%02X', v & 0xFF) }

private static String leHex(Long v, int bytes) {
    StringBuilder sb = new StringBuilder()
    for (int i = 0; i < bytes; i++) sb << String.format('%02X', (v >> (8 * i)) & 0xFF)
    return sb.toString()
}

private static Integer modeByTag(List modes, int tag) {
    def m = (modes ?: []).find { (it.tags ?: []).contains(tag) }
    return m?.mode as Integer
}

private String areaName(Long id) {
    def a = (state.areas ?: []).find { (it.id as Long) == id }
    return a?.name ?: "area ${id}"
}

// Case-, space- and accent-insensitive comparison key, so "entree" matches "Entrée".
// The hub sandbox refuses java.text.Normalizer, hence the table of common Latin accents.
@Field static final String ACCENTED = 'àáâãäåçèéêëìíîïñòóôõöùúûüýÿœæ'
@Field static final List<String> PLAIN = ['a', 'a', 'a', 'a', 'a', 'a', 'c', 'e', 'e', 'e', 'e', 'i', 'i', 'i', 'i', 'n',
                                          'o', 'o', 'o', 'o', 'o', 'u', 'u', 'u', 'u', 'y', 'y', 'oe', 'ae']

private static String foldName(String s) {
    if (s == null) return ''
    StringBuilder sb = new StringBuilder()
    s.toLowerCase().each { String ch ->
        int i = ACCENTED.indexOf(ch)
        sb << (i >= 0 ? PLAIN[i] : ch)
    }
    return sb.toString().replaceAll('\\s+', ' ').trim()
}

private void emit(String name, value, String text, String unit = null) {
    Map evt = [name: name, value: value]
    if (unit) evt.unit = unit
    if (text) evt.descriptionText = "${device.displayName} ${text}"
    if (device.currentValue(name)?.toString() != value?.toString() && text) logInfo text
    sendEvent(evt)
}

private void raiseError(String msg) {
    logError msg
    sendEvent(name: 'lastError', value: msg, descriptionText: "${device.displayName}: ${msg}", isStateChange: true)
}

void logsOff() {
    device.updateSetting("debugEnable", [value: "false", type: "bool"])
    device.updateSetting("traceEnable", [value: "false", type: "bool"])
    logWarn "debug and trace logging disabled"
}

// ── Logging ───────────────────────────────────────────────────────────
//   ⬇️ Rx  ⬆️ Cmd  🔧 Cfg  🌐 Net  ⏰ Sched  📦 Ota  🏷️ Ver  ·  ⚠️ Warn  🛑 Error  🔬 Trace
private String logp(String e) { "${e} ${device.displayName}: " }

void logRx   (String m) { if (debugEnable) log.debug logp('⬇️') + m }
void logCmd  (String m) { if (txtEnable != false) log.info  logp('⬆️') + m }
void logCfg  (String m) { if (txtEnable != false) log.info  logp('🔧') + m }
void logNet  (String m) { if (debugEnable) log.debug logp('🌐') + m }
void logSched(String m) { if (debugEnable) log.debug logp('⏰') + m }
void logOta  (String m) { if (txtEnable != false) log.info  logp('📦') + m }
void logVer  (String m) { log.warn  logp('🏷️') + m }

void logWarn (String m) { log.warn  logp('⚠️') + m }
void logError(String m) { log.error logp('🛑') + m }
void logTrace(String m) { if (traceEnable) log.trace logp('🔬') + m }
void logInfo (String m) { if (txtEnable != false) log.info  "${device.displayName}: ${m}" }
void logDebug(String m) { if (debugEnable) log.debug "${device.displayName}: ${m}" }
