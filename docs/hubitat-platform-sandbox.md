<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat platform: sandbox, Groovy and code saves

What the sandbox allows, how Groovy and the JDK behave in it, what a code save runs, errors, the time, JSON and hex helpers, and the File Manager API. The index of the platform notes is [hubitat-platform-notes.md](hubitat-platform-notes.md).

**Sections**

- [Sandbox and Groovy](#sandbox-and-groovy)
- [Object introspection](#object-introspection)
- [MarkupBuilder (`mkp`) in the sandbox](#markupbuilder-mkp-in-the-sandbox)
- [Time, JSON and hex helpers](#time-json-and-hex-helpers)
- [Locale-aware date/time formatting](#locale-aware-datetime-formatting)
- [What a code save runs](#what-a-code-save-runs)
- [Errors in app and driver code](#errors-in-app-and-driver-code)
- [File Manager API](#file-manager-api)

## Sandbox and Groovy


- **`java.util.Iterator`, `ListIterator` and `Enumeration` can't be declared.** `Iterator a = list.iterator()` fails to compile with `Expression [DeclarationExpression] is not allowed`. `def a = list.iterator()`, `a.remove()` on it, and a cast to `Iterator` are accepted, and so is `Map.Entry a` *(probed 2.5.3.111, C-8 Pro, throwaway app)*.

- **`@CompileStatic` can change behavior without a compile error.** Under static compilation, `Map x = [k: false]` is inferred as `Map<String, Boolean>`, so a later `x.prop = 0.5` stores `true`; and an Elvis result multiplied by a `long` (`(a ?: b) * 1000L`) can throw `ClassCastException` at runtime. Both compiled cleanly *(inferred from a local run under Groovy 2.4.21, the hub's version)*. Annotate only methods whose maps and arithmetic are explicitly typed, and run the method's tests after adding it.
- **`@CompileStatic` rejections come from Groovy 2.4's static type checker, not from the firmware.** Each case below fails the save with the same message stock Groovy 2.4.21 gives, and Groovy 6.0 compiles every one of them, so code that compiles under a newer local Groovy can still fail on the hub *(inferred: from a local compile of each case under Groovy 2.4.21 and 6.0)*:
  - an untyped closure parameter read as a property, as in `list.sort(false) { it.id as int }` on a `List<Map>`: `No such property: id for class: java.lang.Object`. Type the parameter: `{ Map x -> x.get('id') as int }` *(probed 2.5.2.139–2.5.3.104, C-7 and C-8 Pro)*;
  - a list literal of maps assigned to `List<Map>`: `Incompatible generic argument types. Cannot assign java.util.List <java.util.LinkedHashMap> to: java.util.List <Map>`. Start from `new ArrayList<Map>()` and add *(probed 2.5.2.139–2.5.3.104, C-7 and C-8 Pro)*;
  - a map literal assigned by subscript inside a `for (Map r in …)` loop, `got[k] = [status: r.status]`, fails with `No such property: status for class: java.lang.Object` even when the values are written `r.get('status')`. Build the map first and call `got.put(k, m)` *(probed 2.5.2.139–2.5.3.104, C-7 and C-8 Pro)*;
  - `Integer.intdiv(...)` is typed `Number`, so `int h = n.intdiv(60)` fails with `Cannot assign value of type java.lang.Number to variable of type int`; use `.intValue()` *(probed 2.5.2.134–2.5.3.104)*;
  - on a primitive `int` or `long`, `intdiv` compiles: `long s = ms.intdiv(1000)`, `int mid = list.size().intdiv(2)`. Stock Groovy 2.4.12 and older reject it, and the hub's "declared type is correct" wording first appears in 2.4.14, so the hub runs Groovy 2.4.14–2.4.21 *(probed 2.5.2.139–2.5.3.104, C-7 and C-8 Pro; inferred: from compiles of each case under every 2.4 release)*;
  - a closure that reads a `@Field` fails with `Access to user_app_<namespace>_<name>_<typeId>#<FIELD> is forbidden @ line …`; the same `@Field` read directly in the method body compiles. Copy the value to a local before the closure *(probed 2.5.2.139–2.5.3.104, C-7 and C-8 Pro)*.
- **Append a String to a `StringBuilder`, never a GString.** `sb.append("…${x}…")` passes the GString as a `CharSequence`, which `StringBuilder` reads one `charAt()` at a time while the GString rebuilds its text for each call, so the cost grows with the square of its length *(probed 2.5.2.139, C-7, app page render)*.
  - In an app page, one append of a 12.6 KB GString took about 6 s, and the same append with `.toString()` took milliseconds.
  - Stock Groovy 2.4.21 shows the same effect, smaller: 71 ms against 1 ms for 12.6 KB *(inferred: from a local run under Groovy 2.4.21)*.
    - On a single-threaded app, a slow page render also holds every callback queued behind it.
- **The JVM is OpenJDK 11.0.31.** Outbound `httpGet` and `asynchttpGet` requests carry `User-Agent: Apache-HttpClient/5.5.1 (Java/11.0.31)` *(probed 2.5.2.135, C-8 Pro, throwaway app and driver against a LAN test server)*,
  - and staff confirm current firmware runs OpenJDK 11.0.31 *(staff: [gopher.ny](https://community.hubitat.com/t/166827/7))*.
  - Code cannot read the version itself: `System.getProperty` and `Runtime.version()` are refused by the sandbox *(probed 2.5.2.116, throwaway drivers)*.
  - The Java 11 class library is what the allowed imports reach: `String.isBlank()` (Java 11) works, while `String.indent()` (Java 12) saves and then fails at run time *(probed 2.5.2.116, throwaway driver)*.
  - Check a Java 12+ method against this before relying on it; the save will not catch it *(inferred: from the `String.indent()` result)*.
- `@TypeChecked` is not in the [allowed imports](https://developer.docs2.hubitat.com/allowed-imports); saving code that imports it fails with `Importing [groovy.transform.TypeChecked] is not allowed`. `@CompileStatic` is allowed *(probed 2.5.0.148)*.
- The sandbox treats a fully-qualified class name as an implicit import, so an FQN reference to a class missing from the allowed imports is rejected the same way as an `import`: `new java.io.File(...)` with no import fails the save with `Importing [java.io.File] is not allowed` *(regression 2.5.2.135–2.5.3.102, apps/tests/test-architecture-claims.sh)*.
- `java.util.UUID.randomUUID()` is callable from an app *(probed 2.5.2.139, C-7, app that issued confirmation tokens)*.
- `encrypt(String)` / `decrypt(String)` are callable from an app and round-trip; a 60-character `state` string encrypted to 88 characters *(probed 2.5.2.134)*.
  - The on-hub API reference calls it a static-IV helper, so equal inputs encrypt alike *(docs: on-hub shared-utilities)*.
  - The key stays with the hub: Hubitat's [Lock Code Manager docs](https://docs2.hubitat.com/en/apps/lock-code-manager) say encrypted lock codes cannot be read after a migration *(docs: [Lock Code Manager](https://docs2.hubitat.com/en/apps/lock-code-manager))*.
  - A ciphertext made on another hub does not decrypt: `decrypt()` returns `null` without throwing, while it returns `""` for input that is not a ciphertext at all, so code can tell a key change from a corrupt value *(probed 2.5.3.119, two C-8 Pro hubs, throwaway app)*.
    - Whether lock codes use this exact helper is untested.
- `decrypt()` and `encrypt()` are slow, and every call costs the same: about 350 ms on a C-8 Pro and about 830 ms on a C-7 for a 70-character string *(probed 2.5.2.139 C-7 and C-8 Pro, 2.5.3.103 C-8 Pro, throwaway app)*.
  - Decrypting a stored token for each request adds that to every request and poll. Decrypt once and keep the plaintext in memory: a `@Field static ConcurrentHashMap` keyed by `app.id` (or `device.id`) and the secret's name, holding `[ciphertext, plaintext]` so a replaced token misses the cache *(inferred: from the per-call cost and the `@Field static` behaviour below)*.
    - Drop the entry wherever the encrypted value is written or cleared, and in `uninstalled()`. The plaintext never goes into `state`.
- A `password`-type app input is masked only in the page's rendered input: its value comes back in plain text from `/installedapp/statusJson/{id}` (`appSettings[].value`) and from the configure JSON's `settings` map *(probed 2.5.2.134)*. Keep a password in a setting only as long as the code needs it, then `app.removeSetting()` it.
- **How the save reports a sandbox violation** depends on the expression, not the class: an `import` or a constructor of a refused class gives `Importing [java.io.File] is not allowed` (no line); a static call on one gives `Expression [MethodCallExpression] is not allowed: java.lang.System.currentTimeMillis() at line number 3` *(probed 2.5.3.107, throwaway driver)*;
  - a bare reference (`Runtime.runtime`, `x instanceof File`, `def r = Thread`) gives `Expression [ClassExpression] is not allowed: java.lang.Runtime at line number 3`; a typed local or parameter gives `Expression [DeclarationExpression] ...` or `Expression [VariableExpression] ...`. A cast (`(File) x`) is accepted.
  - Only the first violation in the file is reported. Methods refused by name on any receiver: `getClass`, `print`, `printf`, `println`, `sleep`, `invokeMethod`, `getMetaClass`, `setMetaClass`, `getMethods`, `getFields`, `getDeclaredMethods`, `getDeclaredFields`, `getClassLoader`; `wait`, `evaluate` and `getProperties` are accepted.
  - A save that calls `evaluate` is accepted, but the call throws at run time: `evaluate("[a:1]")` fails with `java.lang.SecurityException: Unrestricted script compilation is not allowed from app or driver code`, so parse JSON with `JsonSlurper` instead.
  - `execute()` is refused on a string literal (`"ls".execute()` fails with `Expression [MethodCallExpression] is not allowed: ls.execute() at line number 3`) and on a list literal (`["ls"].execute()`), and accepted on a GString (`"ls ${n}".execute()`) and on an untyped variable (`x.execute()`) *(probed 2.5.2.135, throwaway apps)*.
  - Assigning to a metaclass (`String.metaClass.foo = { -> 1 }`) fails the save with an HTTP 500 compiler error *(probed 2.5.2.135, throwaway apps)*.
  - `location.hub.updateSystemTime(Date)` is accepted at save but throws at run time: `java.lang.SecurityException: OS process execution is not allowed from app or driver code`, and the clock does not change. An app sets the clock through `POST /location/updateTime` on loopback instead ([admin APIs](hubitat-internal-apis-admin.md#hub-details-and-location-settings)) *(probed 2.5.3.157, C-8 Pro, throwaway app)*.
    - `java.lang.Class`, `java.util.concurrent.atomic.AtomicReference`, `java.util.concurrent.Executors`, `java.util.concurrent.locks.ReentrantLock` and `java.util.Timer` are refused; `AtomicIntegerArray`, `Semaphore`, `TimeUnit`, `MessageDigest`, `SimpleDateFormat`, `RoundingMode` and `ConcurrentLinkedQueue` are accepted.
- **App code can't read JVM memory.** `java.lang.Runtime` is refused, and so is `java.lang.management.ManagementFactory.getMemoryMXBean()` (`Expression [MethodCallExpression] is not allowed`). The hub-wide heap figures in `/hub/advanced/freeOSMemoryHistory` (5-minute rows) are the only reading, and nothing reports one app's share *(probed 2.5.3.108, C-8 Pro, throwaway app)*.
- Of `java.util.concurrent.atomic`, only `AtomicInteger` and `AtomicIntegerArray` are allowed imports; `AtomicLong`, `AtomicReference` and `AtomicBoolean` are not, and a fully-qualified reference to one is rejected like an import. Use `AtomicInteger` for a counter and a `synchronized` block otherwise. Allowed from `java.util.concurrent` are `Semaphore`, `ConcurrentHashMap`, `CopyOnWriteArrayList`, `ConcurrentLinkedQueue`, `SynchronousQueue` and `TimeUnit`, and Guava's `Striped` *(docs: [allowed imports](https://developer.docs2.hubitat.com/allowed-imports))*.
- `java.lang.Iterable` is refused too: `x instanceof Iterable` fails the save with `Expression [ClassExpression] is not allowed: java.lang.Iterable` *(probed 2.5.2.135, throwaway app)*.
- **`java.util.zip.GZIPOutputStream`, `GZIPInputStream` and `java.security.MessageDigest` work in an app.** `java.util.zip.CRC32` and `java.util.Queue` are refused (`Importing [...] is not allowed`), the second even as a declared type, while `java.util.concurrent.ConcurrentLinkedQueue` is accepted *(probed 2.5.3.111, C-8 Pro, throwaway app)*.
  - `java.util.function.BiFunction`, `Function`, `Supplier` and `Consumer` are refused as an import (`Importing [java.util.function.BiFunction] is not allowed`) and in `instanceof` *(probed 2.5.3.123, C-8 Pro, throwaway drivers and an app)*.
    - A closure cast to one, named in full (`{ k, v -> … } as java.util.function.BiFunction`), is accepted, and works as `ConcurrentHashMap.compute()`'s function: the save does not check a closure cast's target, and all 46 refused classes in the probe list saved as `{ a -> null } as <class>`.
    - A closure with no parameters in an `as` cast fails the save with HTTP 500 and `BUG! exception in phase 'canonicalization'`, whatever the target: `{ -> 1 } as Runnable`, `{ -> null } as java.util.function.Supplier`, `{ -> 0 } as Comparable`, and a map holding one (`[length: { -> 3 }] as CharSequence`) *(probed 2.5.3.147, C-8 Pro, throwaway drivers)*.
      - Given one parameter, the same casts save, and `{ x -> s.length() }` serves a method called with no argument. A typed `Object[]` parameter is refused (`Importing [[Ljava.lang.Object;] is not allowed`), and so is a class definition (`class X implements CharSequence`) *(probed 2.5.3.147, C-8 Pro, throwaway drivers)*.
- **A closure parameter typed `byte[]` is refused**: `l.collect { byte[] b -> b.length }` fails the save with `Importing [[B] is not allowed`. `List<byte[]>`, a `byte[]` local, method parameter or return type, `b as byte[]` inside a closure, and `for (byte[] b in l)` are accepted *(probed 2.5.3.161, C-8 Pro, throwaway drivers)*.
- **`java.util.Arrays.copyOfRange` is refused** (`Expression [MethodCallExpression] is not allowed: java.util.Arrays.copyOfRange(...)`). Copy with a loop *(probed 2.5.3.161, C-8 Pro, throwaway driver)*.
- **A regex can be given a time limit.** A map of one-parameter closures cast to `CharSequence` (`length`, `charAt`, `subSequence`, `toString`) works as the input of `Pattern.matcher(seq).find()`, and an `IllegalStateException` thrown from `charAt` once a deadline has passed reaches the caller unwrapped: `.*.*.*=x` on a 400-character line stopped at 213 ms with a 200 ms deadline *(probed 2.5.3.147, C-8 Pro, throwaway driver)*.
  - Unbounded, that pattern took 980 ms on a 120-character line *(probed 2.5.3.147, C-8 Pro, throwaway driver)*.
  - Reading through the map costs about 1.2 ms a `find()` on a 330-character line, against 50 µs for a precompiled `Pattern` on the String and 90 to 115 µs for `=~` given the pattern as a String, which compiles it at each call *(probed 2.5.3.147, C-8 Pro, throwaway driver)*.
  - Nested quantifiers that backtrack exponentially on older JDKs finish fast: `^(a+)+$` on 24 `a`s and a `!` in 1 ms, `(\w+\s?)+$` on 35 characters in 1 ms *(probed 2.5.3.147, C-8 Pro, throwaway driver)*.
- An app can make an RSA key pair and sign: `java.security.KeyPairGenerator` (`"RSA"`, 2048 bits), `KeyPair` and `Signature` (`"SHA256withRSA"`) compile and run, giving a 294-byte X.509 public key, a 1,217-byte PKCS#8 private key and a 256-byte signature *(probed 2.5.3.114, C-8 Pro, throwaway app and drivers)*.
  - `java.util.Base64` is refused as a class, not only in a call: `java.util.Base64.getEncoder()` fails the save with `Expression [MethodCallExpression] is not allowed`, `java.util.Base64.encoder` and `x instanceof java.util.Base64` with `Expression [ClassExpression] is not allowed`, and `import java.util.Base64` with `Importing [java.util.Base64] is not allowed`.
  - Groovy's `byte[].encodeBase64()` and `String.decodeBase64()` are the substitute.
- `java.text.Normalizer` is refused: `java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)` fails the save with `Expression [MethodCallExpression] is not allowed`, so accent-insensitive matching needs a hand-written table *(probed 2.5.3.140, C-8 Pro, driver install)*.
- `java.text.ParsePosition` is refused: `def pos = new java.text.ParsePosition(0)` fails the save with `Expression [DeclarationExpression] is not allowed: (pos = new java.text.ParsePosition(0))`. `java.text.SimpleDateFormat` with `setLenient(false)` and `parse(String)` compiles and runs, so a strict date parse checks the whole string with a pattern first *(probed 2.5.2.139, C-7, app push; probed 2.5.3.103, C-8 Pro, throwaway driver naming the class)*.
- **Property names refused at run time.** *(probed 2.5.2.135, throwaway app)*
  - Reading `fields`, `metaClass`, `methods`, `declaredFields`, `declaredMethods`, `declaredConstructors`, `constructors`, `classLoader` or `protectionDomain` as a property throws `java.lang.SecurityException: Subscript property 'fields' is not allowed from app or driver code`, on a Map (`m.fields`, `m['fields']`, `m.classLoader`) as on any object (`"x".classLoader`); read such a map key with `m.get('fields')`.
  - Through a dynamic name (`m."${n}"`) `class` is refused too, while the literal `m.class` and `m.properties` read the map's values. `m[n]` with a variable name is never refused, and `state.fields` and `settings.fields` read null.
- **No class is imported for you.** *(probed 2.5.2.135, throwaway app and driver)*
  - On 2.5.2.135 a type annotation with any of `DataType`, `HubAction`, `HubMultiAction`, `Protocol`, `DeviceWrapper`, `ChildDeviceWrapper`, `Event`, `Hub`, `HexUtils`, `JsonSlurper`, `JsonOutput`, `Field`, `ConcurrentHashMap` and the other hub and JDK helpers fails to compile (`unable to resolve class DataType`) unless imported; only Groovy's own default packages (`groovy.util.XmlSlurper`) resolve.
  - The bare name `DataType` still works without an import, in apps and drivers, because the script has a `DataType` property holding `hubitat.zigbee.zcl.DataType`; bare `HubAction` or `Protocol` reads null.
- **Code may define a method with a platform method's name, with any return type, and its own definition answers.** An app defining `String now()`, `void getLocation()`, `Integer getRequest()`, `def render(Map)`, `String getHubFiles(String)`, `List getTemperatureScale()` and `def timeToday(String, TimeZone)` compiled, and each call from the app returned the app's value *(probed 2.5.3.152, C-8 Pro, throwaway app)*; a driver defining `String now()`, `void getLocation()`, `Integer getDevice()` and `List getTemperatureScale()` did the same *(probed 2.5.3.153, C-8 Pro, throwaway driver)*.
  - The bare `location`, and a driver's bare `device`, still read the platform's object when the code defines `getLocation()` or `getDevice()` *(probed 2.5.3.152, C-8 Pro, throwaway app; probed 2.5.3.153, C-8 Pro, throwaway driver)*. An app's own `getRequest()` and `getParams()` do replace `request` and `params` in its mapping handlers *(probed 2.5.3.152, C-8 Pro, throwaway app)*.

## Object introspection


Ways to look at an object's surface, picked by what you need:

- **Just the runtime class name:** [`getObjectClassName(value)`](https://developer.docs2.hubitat.com/common-methods-object). The docs present it as the allowed alternative to `value.getClass()`; they don't say that the hub rejects `getClass()` when the code is saved (see [Sandbox and Groovy](#sandbox-and-groovy)), so a `try`/`catch` can't guard it *(regression 2.5.2.129–2.5.3.102, apps/tests/test-architecture-claims.sh)*. Routine pattern in exception handlers: `"${getObjectClassName(e)}: ${e.message}"`.
- **Live bean-property snapshot:** `obj.properties.each { k, v -> ... }`. Returns the Groovy bean-accessor map of every readable getter with its current value. Used by `drivers/tests/DeviceInspector.groovy` to dump the full `DeviceWrapper` surface in one line. Best for objects whose useful state IS bean properties (`device`, `location`, `hub`, parsed Maps); much smaller surface for objects whose API is parameterized methods (e.g. `zigbee.properties` returns only 6 entries *(probed 2.5.2.135, throwaway driver)*).
- **Full API surface with signatures:** not available *(false 2.5.0.148; probed 2.5.2.135)*.
  - The save rejects any call named `getMethods()`, `getFields()`, `getDeclaredMethods()`, `getDeclaredFields()` or `getClassLoader()`, whatever the receiver (`Expression [MethodCallExpression] is not allowed: cls.getMethods() at line number 58`), so a driver built on them no longer saves, and reading them as properties (`cls.methods`) throws at run time (see [Sandbox and Groovy](#sandbox-and-groovy)).
  - `Runtime.runtime.availableProcessors()` is refused too; use `/hub/cpuInfo` for CPU and core-count data *(probed 2.5.0.148, C-8 Pro)*.

## MarkupBuilder (`mkp`) in the sandbox


- Inside `groovy.xml.MarkupBuilder`, the `mkp` accessor resolves to **null within nested tag closures**: `mkp.yieldUnescaped(...)` / `mkp.yield(...)` throw `NullPointerException` (`Cannot invoke method yieldUnescaped() on null object`) *(regression 2.5.2.135–2.5.3.102, apps/tests/test-architecture-claims.sh, `yieldUnescaped` only)*.
  - `mkp` is a property (getter) access the sandbox returns null for, whereas tag *method* calls (`svg`, `path`, `td`, …) route through the builder's `methodMissing` and work. Emit raw markup (e.g. inline SVG) as nested builder tags, not via `mkp` *(probed firmware not recorded, a served report page in a community app)*.
    - Hyphenated attribute names (`stroke-width`, `stroke-linecap`) must be quoted string keys in the attribute map.

## Time, JSON and hex helpers


Read back with the location in a UTC−5 zone with daylight saving time:

- `timeToday(s)` accepts `"H:mm"`, `"HH:mm"` and a full date-time; for a date-time it takes the wall-clock time as written and ignores the offset (`"2026-03-08T02:30:00.000-0500"` gives today 02:30 local). Seconds are zeroed, and `"08:00:30"` throws `ParseException`. With a `TimeZone` argument the result is that time today in that zone *(probed 2.5.2.135, throwaway app)*.
- `toDateTime(s)` accepts `yyyy-MM-dd'T'HH:mm:ss.SSSZ` (with `-0400`, `+0000` or `Z`), the same with `-04:00`, with or without milliseconds, and a bare `yyyy-MM-dd` (midnight in the location's zone). It throws `ParseException` (`Unparseable date: "..."`) for a date-time without a zone, a missing seconds field, a space instead of `T` and `"14:00"` *(probed 2.5.2.135, throwaway app)*.
- `parseJson(s)` behaves as `groovy.json.JsonSlurperClassic`: a HashMap or ArrayList with Integer, Long and BigDecimal numbers; `JsonException` (`Lexing failed on line: 1, column: 2, ...`) for bad JSON or a `//` comment; `IllegalArgumentException` for null or empty text; `NullPointerException` for a bare scalar such as `"5"` *(probed 2.5.2.135, throwaway app)*.
  - `new groovy.json.JsonSlurper().parseText()` also rejects a `//` comment with a `JsonException`, so a user-edited JSON config file must be plain JSON *(probed 2.5.2.134, Hub Inspector loading a File Manager overrides file with one trailing comment)*.
- `HexUtils.hexStringToByteArray` pads odd-length input with a leading 0 and reads a non-hex digit as -1 instead of throwing. `byteArrayToHexString` and `intArrayToHexString` print upper case. `integerToHexString(v, n)` pads to n bytes but never truncates (`(300, 1)` gives `12C`). `hexStringToInt("FFFFFFFF")` throws `NumberFormatException` *(probed 2.5.2.135, throwaway app)*.
- `DataType` constants are the ZCL type ids as Integers (`UINT8` 32, `ENUM8` 48, `ARRAY` 72), and `DataType.getLength` gives the byte count (`UINT48` 6) or -1 for `STRING_CHAR` and `ARRAY` *(probed 2.5.2.135, throwaway app)*.
- `convertTemperatureIfNeeded(value, scale, precision)` (on-hub `shared-utilities`) returns a String rounded toward positive infinity, trailing zeros kept: on a °C hub, `(21.25, "C", 1)` gives `"21.3"`, `(-3.45, "c", 1)` `"-3.4"` and `(70, "F", 0)` `"22"` (21.1 °C rounded up). An unknown scale or a null value gives null, and a String value throws `MissingMethodException` *(probed 2.5.2.135, throwaway driver)*.

## Locale-aware date/time formatting


- The `format*` helpers (on-hub `shared-date-time`) need firmware 2.5.0.143 or later; older hubs throw `MissingMethodException` *(staff: [gopher.ny](https://community.hubitat.com/t/163415/6))*. Gate on `location.hub.firmwareVersionString` or document a minimum firmware.
- **With the date format set to MDY, DMY or YMD, `formatDate(Date)` returns `7/13/2024`, `13/7/2024` or `2024/7/13` (no padding) and `formatShortDate(Date)` `7/13`, `13/7` or `7/13`.** The time helpers follow the 12 or 24-hour clock setting (`formatTimeHourMinute` gives `1:25pm` or `13:25`) *(probed 2.5.2.135, C-8 Pro, throwaway app and driver; docs: on-hub shared-date-time)*.
  - `formatActivityDateTime(date)` gives `2024-07-13 1:25:00 pm EDT` and takes a Date or a long; `formatActivityDateTimeShort` gives `7/13 1:25pm`. All use the location's time zone, and a null argument returns `""`.
  - `formatDate(long)`, `formatDate(String)` and `formatDate(Date, String)` throw `MissingMethodException`, and an app that declares its own `formatDate(long)` keeps it beside the platform's `formatDate(Date)`.
- `new Date(ms).format("yyyy-MM-dd HH:mm:ss", location.timeZone)` is Groovy's `Date.format`: a null time zone or a null pattern throws `NullPointerException`, an unknown pattern letter `IllegalArgumentException` (`Illegal pattern character 'q'`), and an empty pattern returns `""`. `location.timeZone` is a `java.util.TimeZone`, and the JVM default zone follows the hub's time zone setting: after the setting changed to Asia/Tokyo, `Date.format(pattern)` without a zone and `Date.toString()` read Tokyo time *(probed 2.5.2.135, C-8 Pro, throwaway app and driver)*.

## What a code save runs


- **A save runs the static pages too.** Saving an app runs `definition()`, the `preferences` block and the body of every static page (`page(name: ...) { ... }`), so a static page that throws rejects the save *(probed 2.5.2.135, throwaway apps and drivers)*.
  - The reply carries the exception's message and the line of the top-level statement, with the script named `Script1`: `No signature of method: Script1.nosuchMethodProbe() is applicable for argument types: () values: [] on line <span id='errorLine'>2</span>`, where line 2 is the `preferences {` line. Page methods (`dynamicPage`) are not run at save.
- **What that code sees.** In an app save, `settings` is null (a static page reading `settings.x` fails the save with `Cannot get property 'x' on null object`; use `settings?.x`), while `state` is an empty map and `location`, `app`, `log` and `now()` work (`atomicState` is null) *(probed 2.5.2.135, throwaway apps and drivers)*.
  - The `app` object is an `InstalledAppWrapper` whose `id`, `label`, `name`, `installed`, `appTypeId` and `parentAppId` read null, `getInstallationState()` gives `INCOMPLETE`, and `getChildApps()` and `getChildDevices()` give `[]`; it reads the same at the first save of an app and at a later save of an existing one.
  - In a driver save, `state` is an empty map, `location` works (`location.temperatureScale` reads the hub's scale), and `device` and `settings` are null.
- **Driver preferences are evaluated per device.** The `preferences` block runs again for each device, with that device's `state` and `device` bound: a title built from `state.flag` changed after a command set the flag, and an input inside `if (state?.flag)` appeared on that device only. *(probed 2.5.2.135, throwaway driver)*.
- A guard such as `if (device && isGen3()) { input(...) }` in a driver's `preferences` block shows an input on one model only: one driver type showed 17 preferences on one plug model and 14 on another, differing only by the guarded block *(probed firmware not recorded, one driver on two plug models)*. The `device &&` half is needed because `device` is null where the block renders outside a device, as in a driver save *(inferred: from `device` reading null in a driver save, above)*.
- **An app can replace its own code while it runs.** *(probed 2.5.2.135, throwaway app)*
  - An app that posted its own new source to `/app/ajax/update` over loopback got `success`, and the running invocation went on executing the old code to the end: the old `@Field static final` value, and closures it had not called before the save (400 of them in a 146k-character app) loaded without error, even after a loopback GET of the app's page had already rendered the new version.
  - A `runIn()` scheduled by the old code ran the new code. So the `NoClassDefFoundError` on a closure class some apps hit when updating themselves needs some other condition, not reproduced here.
- **`updateSelfFromUrl(String url)` replaces an app's own type with the Groovy file at `url`.** It returns `true` when the source was replaced: the code version went up by one, and the app's page rendered the new code on its next load. The calling method, `appButtonHandler` included, keeps running the old code until it returns *(probed 2.5.3.104–2.5.3.124, C-8 Pro, throwaway app)*.
  - `updated()` and `installed()` are not called and `state` is kept, so an update that needs a re-init starts one itself: a `runIn(2, "updated")` made by the old code after a `true` return runs the new code's `updated()`.
  - A File Manager file over loopback (`http://127.0.0.1:8080/local/<file>`) works *(probed 2.5.3.124, C-8 Pro, throwaway app)*,
  - and so does an HTTPS GitHub raw URL *(probed 2.5.3.104, C-8 Pro, throwaway app)*.
  - A refused update returns `false` within about 0.15 s, leaves the type and its code version as they were and writes no log line; a successful one took about 1.6 s. Refused: a source that does not compile, a source whose `definition` names another app, and a URL that answers 404 *(probed 2.5.3.140, C-8 Pro, throwaway app)*.
- It returns `false`, logs nothing and leaves the code as it was when the source fails to compile, the URL answers 404, or the source's `definition` name or namespace differs from the app's *(probed 2.5.3.104–2.5.3.124, C-8 Pro, throwaway app)*.
  - Drivers don't have it: the call throws `MissingMethodException` *(probed 2.5.3.104–2.5.3.124, C-8 Pro, throwaway driver)*.
  - HPM calls it from a `runInMillis` job, only when `verifyHEVersion("2.5.3.103")` passes, and posts to the code editor on older firmware *(community: [HPM `Package_Manager.groovy` v1.9.16](https://github.com/HubitatCommunity/hubitatpackagemanager/blob/main/apps/Package_Manager.groovy))*.
    - A child app updating its own type was not tested.
- **Compile limits.** A string literal over 65,535 UTF-16 units fails the compile (`String too long`). While such a compile was outstanding every other code save on the hub timed out for about 2 hours, reads stayed fast, and the hub recovered without a reboot. Figures are in `apps/CodeManager/docs/FEASIBILITY.md` *(probed 2.5.1.147, C-8 Pro)*.
  - Size is not the limit a long source meets first: a hub compiled an app whose top-level file was 770 KB and whose source came to 3,266,511 bytes once its 19 `#include` libraries were resolved *(probed firmware not recorded, a live app)*.
  - A class also has one constant pool, limited to 65,535 entries, and Groovy 2.4 uses an entry for each dynamic call site. A very large app reaches it before any single method is too long; moving a method's body into a closure, which is a class of its own, frees entries *(community: [kingpanther13](https://github.com/kingpanther13/Hubitat-local-MCP-server/blob/main/resources/hub2-source/README.md))*.
- **A timed-out save may still land.** A save of a 2.7 MB app source through `/app/ajax/update` completed 2.5 to 3.5 minutes after the POST, the app's `httpPost` then timed out about 2 minutes later, and writes sent right after timed out within 15 to 20 s each. Read `lastModified` or the version back before treating a timed-out save as failed *(probed 2.5.2.139, C-7, app update log)*.
- **Code push does NOT trigger `updated()`**: pushing new source code takes effect immediately, but does not call `updated()`/`initialize()`. Subscriptions and `state` from the old code persist *(regression 2.5.2.129–2.5.3.102, apps/tests/test-architecture-claims.sh)*. Re-save the app's preferences to trigger a clean re-init.
- `updated()` runs on Done, as [documented](https://developer.docs2.hubitat.com/app/overview). Subscriptions created in it **survive a code push** (a push does not re-run `initialize()`) *(regression 2.5.2.129–2.5.3.102, apps/tests/test-architecture-claims.sh)*,
  - and a device input assigned on a **sub-page** saves the setting but does not arm its subscription until a Done runs `initialize()`: a sub-page save without Done stored the device with no subscription and no `updated()` call, and the next Done on the main page armed it *(probed 2.5.2.135, throwaway app)*.
    - So a freshly-pushed or sub-page-configured app whose subscription isn't firing almost always never ran `initialize()` with that setting present; the subscription was not dropped.

## Errors in app and driver code


What app and driver code sees when it fails; the HTTP side is in [internal APIs](hubitat-internal-apis.md) (App configuration):

- An uncaught exception is logged once at `error` level as `<class>: <message> on line <N> (method <name>)`, N being the line that threw in the app's source. A page method's error names the page method; a static page body's error says `(method run)` *(probed 2.5.2.135, throwaway apps and drivers)*.
- When `installed()` throws on the first Done, the instance is installed anyway. Its `state` writes are dropped and its `atomicState` writes kept, and so are the `subscribe()` and `runIn()` calls it made before the throw. A driver's `installed()` that throws leaves the device created, with the driver's `state` writes dropped *(probed 2.5.2.135, throwaway apps and drivers)*.
- A device property that does not exist reads null: `device.typeId`, `device.room` and `device.nosuchProp` throw nothing. So does `device.currentNosuch` *(probed 2.5.2.135, throwaway apps and drivers)*.
- **An exception in a driver command stays in the driver.** A command that threw `IllegalStateException` logged the error on the device, and the calling app ran on past the call. The app needs no `try`/`catch` around the command to contain it *(probed 2.5.2.129, test driver and app)*.
  - It also cannot see it: a driver command that let `SocketTimeoutException`, `NoHttpResponseException` or `MissingMethodException` escape logged the error on the device, and the calling app's `try`/`catch` caught nothing *(probed 2.5.3.146, C-8 Pro, apps/tests/PushoverNotificationTester.groovy calling the Pushover driver)*.
- **A command the device does not have throws in the caller.** `dev.wet()` on a Virtual Switch threw `java.lang.IllegalArgumentException: Command 'wet' is not supported by device '<label>' (<id>).` in the calling app, which a `try`/`catch` there catches; `dev.hasCommand('wet')` returned false and `hasCommand('off')` true *(probed 2.5.3.123, C-8 Pro, throwaway app)*.
  - A capability input does not guarantee a command: `capability.waterSensor` lists physical sensors that have no `wet()`. Check `hasCommand` before a command that only some drivers declare.
  - A method the driver has but does not declare as a command throws the same `IllegalArgumentException` when an app calls it on a picked device, and `hasCommand` is false for it; `/device/runmethod` and a parent's `ChildDeviceWrapper` do run such a method *(probed 2.5.3.124, C-8 Pro, throwaway app, a community driver's helper method)*.

## File Manager API


The file methods, the file-name rule and their signatures are documented (on-hub `shared-files`). There is no append and no rename, so adding a line means downloading the whole file and uploading it again: `appendHubFile`, `appendToHubFile` and a three-argument `uploadHubFile` throw `MissingMethodException` *(probed 2.5.3.102, C-8 Pro, throwaway driver)*.

`appendHubFile` with byte[] or String content and `renameHubFile(String, String)` throw it from an app too *(probed 2.5.3.108, C-8 Pro, throwaway app)*.

For a missing file, `downloadHubFile` threw `java.nio.file.NoSuchFileException` on a C-7 and on a C-8 Pro, although the docs said it returns null *(probed 2.5.2.129–2.5.2.135; false 2.5.3.102)*.

On 2.5.3.102 it returned null, as the docs say *(probed 2.5.3.102, C-8 Pro, throwaway app and driver; docs: on-hub shared-files; false 2.5.3.105)*.

From 2.5.3.105 it throws `NoSuchFileException` again, the file name as message *(probed 2.5.3.105–2.5.3.152, C-8 Pro, throwaway app and driver)*. Code treats a null return and `NoSuchFileException` the same way.

The name rule and what each call does with a bad name differ *(probed 2.5.2.135–2.5.3.102, C-8 Pro, throwaway app and driver)*:

| Call | Missing file | Bad name (`a b.txt`, `x/y`, `é`) | `.hidden` | `""` | null |
|---|---|---|---|---|---|
| `uploadHubFile` | creates it | ignored, nothing written, no exception (`(`, `é` and `'` rechecked *(probed 2.5.3.152, C-8 Pro, throwaway app)*) | `IllegalArgumentException` | `FileSystemException` | `NullPointerException` |
| `downloadHubFile` | `NoSuchFileException` (the name as message) up to 2.5.2 and from 2.5.3.105; null on 2.5.3.102 | `IllegalArgumentException` | not tested | `FileSystemException` | returns null |
| `deleteHubFile` | nothing | `IllegalArgumentException` (`é` tested) | not tested | not tested | nothing |

- The `IllegalArgumentException` message is "Invalid file name {name} valid characters are: a-z, A-Z, 0-9, - and _"; dots inside a name (`zz..txt`) are accepted *(probed 2.5.2.135, throwaway app)*.
  - `getHubFiles()` returns an ArrayList of `com.hubitat.hub.service.fileManager.FileManagerEntry` whose `name`, `type` (`file`), `size`, `date` (epoch milliseconds) and `id` are all Strings, readable by property or subscript (`entry["name"]`); `toMap()` has the keys `id`, `type`, `name`, `size`, `date`. A folder that does not exist lists nothing.
  - With no argument the list also holds the File Manager folders, as entries whose `type` is `dir` beside the `file` entries *(probed 2.5.3.152–2.5.3.153, C-8 Pro, throwaway app)*.
  - A `dir` entry's `size` is `"0"` and it has no `date`: `toMap()` holds only `id`, `type`, `name`, `size` *(probed 2.5.3.153, C-8 Pro, throwaway app)*.
  - `getHubFiles(folder)` lists that folder's files and subfolders, the same entry shapes; `folder/` lists the same, and `folder/sub` a nested folder *(probed 2.5.3.153, C-8 Pro, throwaway app)*.
  - An empty byte array writes an empty file, and null bytes do not throw.
  - A file's `size` in the list is its byte count as soon as `uploadHubFile` returns, for a new file of 0 bytes to 300 KB and for an overwrite that shrinks it (1,000 to 5 bytes) *(probed 2.5.3.158, C-8 Pro, throwaway app)*.
- **App code cannot read, write or delete a file inside a folder.** A name with a `/` is outside the rule *(probed 2.5.3.153, C-8 Pro, throwaway app)*:
  - `uploadHubFile("folder/name", bytes)` throws nothing and writes nothing, neither in the folder nor at the top, and does not create a missing folder.
  - `downloadHubFile` and `deleteHubFile` with `folder/name` throw `IllegalArgumentException` "Invalid file name folder/name valid characters are: a-z, A-Z, 0-9, - and _".
  - `deleteHubFile(folder)` on a folder that holds a subfolder throws nothing and the folder stays.

Append cost grows with file size: a one-row append took about 11 to 17 ms at 1 KB and 200 to 390 ms at 8 MB in an app on a C-8 Pro or a C-7, and copying the byte arrays directly was faster than the usual logger pattern (`new String(bytes) + row`, `getBytes()`) at larger sizes. Rule Machine's "Append to local file" (`actSubType` `getAppendLocalFile`) also slows with file size, so it rewrites the whole file as apps must. It appends the text with no newline *(probed 2.5.2.129, throwaway app)*.

Writing a new file costs far less than rewriting one. `uploadHubFile` of a new file took 14 to 15 ms from 11 KB to 574 KB (one writer, median of 12), `downloadHubFile` 0 to 3 ms and `deleteHubFile` about 1 ms, so the size of the file is not what makes an append slow. `getHubFiles()` took 172 ms with 285 files *(probed 2.5.3.111, C-8 Pro, throwaway app)*. On a C-7 the upload took 25 to 30 ms from 57 KB to 574 KB (52 ms at 11 KB, the first size run) and `getHubFiles()` 257 ms with 392 files *(probed 2.5.2.139, C-7, throwaway app)*.

Two writers appending to the same file at once lose rows with no exception: both download the same content and the last upload wins (C-8 Pro, 1 KB to 4 MB, every burst lost all rows but one) *(probed 2.5.2.129)*. `singleThreaded: true` prevents this inside one app only; nothing in the sandbox locks a file across apps *(inferred from the File Manager API, which has no lock or append)*.

Appends from several apps to their own files slow each other down, and past a few MB in flight the time per append jumps to about 2 s (C-8 Pro) or 3 s (C-7), up to 8.6 s and 7.1 s at 4 MB with 8 files at once. The upload step grows with the number of concurrent uploads even at 1 KB, so File Manager writes appear to be serialized hub-wide. The cause (garbage collection, a write lock) is not verified *(probed 2.5.2.129, throwaway app)*.

Below 1 MB, an append stays cheap, so a log split into files capped at a few hundred KB keeps each append near the cost of a new file. Median of 5 one-row appends, the logger pattern, one writer: 4 ms at 1 KB, 6 ms at 64 KB, 7 ms at 128 KB, 9 ms at 256 KB, 14 ms at 512 KB, 30 ms at 1 MB and about 0.8 s at 8 MB. With 4 apps appending to their own files at once, the median per append was 12 ms at 64 KB, 20 to 23 ms at 256 KB and 86 ms at 1 MB, where the slowest took 1.0 s; 8 at once at 64 KB took 17 ms (max 42) *(probed 2.5.3.119, C-8 Pro, throwaway app)*.

File Manager has a 1 GB quota on every hub model, and it is the only storage apps can write *(staff: [bertabcd1234](https://community.hubitat.com/t/156552/2))*. `freeSpace` from `GET /hub/fileManager/json` plus the sizes of the files listed comes to about 960 MiB (1,006.3 to 1,006.5 million bytes) on two C-8 Pros, one with 3 files and one with 290 *(probed 2.5.3.119, C-8 Pro)*. No limit on the number of files is documented, and none has been tested.
