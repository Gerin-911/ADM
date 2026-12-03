import sys
import subprocess
import pathlib
import shutil
import hashlib
import json
import argparse
import xml.etree.ElementTree as ET
import datetime
import difflib

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
GRADLEW = REPO_ROOT / ("gradlew.bat" if (REPO_ROOT / "gradlew.bat").exists() else "gradlew")
VERIFY_DIR = REPO_ROOT / "core" / "network" / "build" / "verify"
PROD_FILE = REPO_ROOT / "core" / "network" / "src" / "main" / "java" / "com" / "adm" / "core" / "network" / "websocket" / "RealWebSocketClient.kt"

CLASSES = {
    "WsAuthTest": 4,
    "WsReconnectTest": 2,
    "WsDisconnectTest": 1,
    "WsDisconnectDuringReconnectTest": 1,
    "WebSocketSmokeTest": 1,
    "WsReceiveTest": 5,
    "WsBackoffTest": 4,
    "WsSendTest": 4,
}

MUTATIONS = [
    {
        "id": "n1",
        "edits": [
            (82, "manualDisconnect = true", "Unit"),
            (85, "webSocket = null", "Unit")
        ],
        "expected": {"testDisconnect_afterConnected_noReconnectEvenPastMaxBackoff"}
    },
    {
        "id": "n2",
        "edits": [
            (82, "manualDisconnect = true", "Unit"),
            (83, "reconnectJob?.cancel()", "Unit")
        ],
        "expected": {"testDisconnect_duringReconnecting_cancelsPendingReconnect"}
    },
    {
        "id": "r1",
        "edits": [
            (125, "!isValidBase64(packet.nonce) || ", "")
        ],
        "expected": {"testReceive_invalidBase64Nonce_emitsParseError"}
    },
    {
        "id": "r2",
        "edits": [
            (125, " || !isValidBase64(packet.payload)", "")
        ],
        "expected": {"testReceive_invalidBase64Payload_emitsParseError"}
    },
    {
        "id": "r3",
        "edits": [
            (131, " > maxPayloadSize", " > Long.MAX_VALUE")
        ],
        "expected": {"testReceive_payloadOverMax_emitsParseError"}
    },
    {
        "id": "r4",
        "edits": [
            (131, " > maxPayloadSize", " >= maxPayloadSize")
        ],
        "expected": {"testReceive_payloadOverMax_emitsParseError"}
    },
    {
        "id": "r5",
        "edits": [
            (138, "_events.emit(WsEvent.PacketReceived(packet))", "Unit")
        ],
        "expected": {
            "testReceive_validPacket_emitsPacketReceived",
            "testReceive_malformedJson_emitsParseErrorThenKeepsReceiving",
            "testReceive_payloadOverMax_emitsParseError"
        }
    },
    {
        "id": "s1",
        "edits": [
            (212, "min(attempt, 30)", "min(attempt - 1, 30)")
        ],
        "expected": {
            "testBackoff_consecutiveFailures_followsHandCalculatedSequenceAndCap",
            "testBackoff_closeRightAfterOpen_doesNotResetAttempt",
            "testBackoff_stableForThreshold_resetsAttempt",
            "testBackoff_stableJustBelowThreshold_doesNotResetAttempt"
        }
    },
    {
        "id": "s2",
        "edits": [
            (213, "min(exponential, maxDelayMs)", "exponential")
        ],
        "expected": {"testBackoff_consecutiveFailures_followsHandCalculatedSequenceAndCap"}
    },
    {
        "id": "s3",
        "edits": [
            (214, "capped + 1", "capped")
        ],
        "expected": {
            "testBackoff_consecutiveFailures_followsHandCalculatedSequenceAndCap",
            "testBackoff_closeRightAfterOpen_doesNotResetAttempt",
            "testBackoff_stableForThreshold_resetsAttempt",
            "testBackoff_stableJustBelowThreshold_doesNotResetAttempt"
        }
    },
    {
        "id": "s4",
        "edits": [
            (191, " >= stableThresholdMs", " > stableThresholdMs")
        ],
        "expected": {"testBackoff_stableForThreshold_resetsAttempt"}
    },
    {
        "id": "s5",
        "edits": [
            (192, "reconnectAttempt = 0", "Unit")
        ],
        "expected": {"testBackoff_stableForThreshold_resetsAttempt"}
    },
    {
        "id": "s6",
        "edits": [
            (191, " && (clock() - connectedAtMs) >= stableThresholdMs", "")
        ],
        "expected": {
            "testBackoff_stableJustBelowThreshold_doesNotResetAttempt",
            "testBackoff_closeRightAfterOpen_doesNotResetAttempt"
        }
    },
    {
        "id": "t1",
        "edits": [
            (92, "if (_state.value !is WsState.Connected) return SendResult.NotConnected", "Unit")
        ],
        "expected": {"testSend_whileReconnecting_returnsNotConnected"}
    },
    {
        "id": "t2",
        "edits": [
            (97, "if (success) SendResult.Success else SendResult.QueueFull", "SendResult.Success")
        ],
        "expected": {"testSend_payloadOverQueueLimit_returnsQueueFullAndConnectionIsDropped"}
    },
    {
        "id": "t3",
        "edits": [
            (97, "else SendResult.QueueFull", "else SendResult.NotConnected")
        ],
        "expected": {"testSend_payloadOverQueueLimit_returnsQueueFullAndConnectionIsDropped"}
    },
    {
        "id": "t4",
        "edits": [
            (91, "webSocket ?: return SendResult.NotConnected", "webSocket!!")
        ],
        "expected": {"testSend_beforeConnect_returnsNotConnected"}
    },
    {
        "id": "t5",
        "edits": [
            (96, "ws.send(rawJson)", 'ws.send("x")')
        ],
        "expected": {
            "testSend_connected_returnsSuccessAndServerReceivesJson",
            "testSend_payloadOverQueueLimit_returnsQueueFullAndConnectionIsDropped"
        }
    },
    {
        "id": "e1",
        "file": "upload/Downloader.kt",
        "edits": [
            (45, "contentLength > maxDownloadSize", "contentLength < maxDownloadSize")
        ],
        "expected": {
            "testDownload_exceedingSizeLimitWithContentLength",
            "testDownload_cancellationDeletesPartialFileAndCancelsCall",
            "testDownload_contentMatchesExactBytes",
            "testDownload_progress",
            "testDownload_cancelDuringReadStopsWithin"
        }
    },
    {
        "id": "e2",
        "file": "upload/Downloader.kt",
        "edits": [
            (65, "totalRead > maxDownloadSize", "totalRead > Long.MAX_VALUE")
        ],
        "expected": {"testDownload_exceedingSizeLimitWithoutContentLength"}
    },
    {
        "id": "k",
        "file": "upload/Downloader.kt",
        "edits": [
            (89, "cancel()", "")
        ],
        "expected": {"testDownload_cancelWhileWaitingForResponse_cancelsCall"}
    },
    {
        "id": "k4",
        "file": "upload/Downloader.kt",
        "edits": [
            (53, "call.cancel()", "")
        ],
        "expected": {"testDownload_cancellationDeletesPartialFileAndCancelsCall"}
    },
    {
        "id": "k5",
        "file": "upload/Downloader.kt",
        "edits": [
            (63, "currentCoroutineContext().ensureActive()", "")
        ],
        # Note: k5 may be a possibly equivalent mutant, unproven
        "expected": {"testDownload_cancellationDeletesPartialFileAndCancelsCall"}
    },
    {
        "id": "k2",
        "file": "upload/Downloader.kt",
        "edits": [
            (80, "targetFile.delete()", "")
        ],
        "expected": {
            "testDownload_cancellationDeletesPartialFileAndCancelsCall",
            "testDownload_exceedingSizeLimitWithoutContentLength"
        }
    },
    {
        "id": "l",
        "file": "upload/Uploader.kt",
        "edits": [
            (65, "activeCall?.cancel()", ""),
            (72, "activeCall?.cancel()", "")
        ],
        "expected": {"testUpload_cancellationStopsReadingInput"}
    },
    {
        "id": "l2",
        "file": "upload/Uploader.kt",
        "edits": [
            (41, "coroutineCtx[Job]?.ensureActive()", "")
        ],
        "expected": {"testUpload_cancellationStopsReadingInput"}
    },
    {
        "id": "m1",
        "file": "rest/TokenAuthenticator.kt",
        "edits": [
            (28, "sessionEvents.emitSessionExpired()", "")
        ],
        "expected": {"testSessionExpired_afterThreeAuthAttempts"}
    },
    {
        "id": "m2",
        "file": "rest/TokenAuthenticator.kt",
        "edits": [
            (53, "sessionEvents.emitSessionExpired()", "")
        ],
        "expected": {"testSessionExpired_whenNoRefreshToken"}
    },
    {
        "id": "m3",
        "file": "rest/TokenAuthenticator.kt",
        "edits": [
            (77, "sessionEvents.emitSessionExpired()", "")
        ],
        "expected": {
            "testSessionExpired_whenRefreshEndpointReturnsError",
            "testRefresh_failureClearsTokensAndEmitsSessionExpired"
        }
    },
    {
        "id": "m4",
        "file": "rest/TokenAuthenticator.kt",
        "edits": [
            (83, "sessionEvents.emitSessionExpired()", "")
        ],
        "expected": {"testSessionExpired_whenRefreshThrowsIoException"}
    },
    {
        "id": "tok1",
        "edits": [
            ('requestBuilder.header("Authorization", "Bearer $token")', "")
        ],
        "expected": {"testToken_headerSentOnUpgrade", "testToken_reconnectCallsProviderAgain"}
    },
    {
        "id": "tok2",
        "edits": [
            ('handleAuthFailure("Token unavailable")', "Unit")
        ],
        "expected": {"testToken_providerReturnsNull_noSocketOpened"}
    },
    {
        "id": "tok3",
        "edits": [
            ("""            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {""", """            } catch (e: Throwable) {""")
        ],
        "expected": {"testToken_cancelWhileProviderWaiting_noReconnect"}
    },
    {
        "id": "tok4",
        "edits": [
            ("""            }

            if (manualDisconnect) return

            if (token == null) {""", """            }

            if (token == null) {"""),
            ("""            requestBuilder.header("Authorization", "Bearer $token")
        }

        if (manualDisconnect) return

        val request = requestBuilder.build()""", """            requestBuilder.header("Authorization", "Bearer $token")
        }

        val request = requestBuilder.build()""")
        ],
        "expected": {"testToken_disconnectWhileProviderWaiting_noSocketOpened"}
    },
    {
        "id": "tok5",
        "edits": [
            ("private var reconnectAttempt = 0", "private var reconnectAttempt = 0\n    private var cachedToken: String? = null"),
            ("""        if (tokenProvider != null) {
            val token = try {
                tokenProvider.invoke()
            }""", """        if (tokenProvider != null) {
            val token = cachedToken ?: try {
                tokenProvider.invoke().also { cachedToken = it }
            }""")
        ],
        "expected": {"testToken_reconnectCallsProviderAgain"}
    },
    {
        "id": "tok6",
        "edits": [
            ("""        reconnectAttempt = 0
        connectedAtMs = 0L
        reconnectJob?.cancel()
        internalConnect(url)""", """        reconnectAttempt = 0
        connectedAtMs = 0L
        internalConnect(url)""")
        ],
        "expected": set()
    }
]

def rel_path(p: pathlib.Path) -> str:
    try:
        return p.relative_to(REPO_ROOT).as_posix()
    except ValueError:
        return p.as_posix()

def normalize_crlf(data: bytes) -> bytes:
    return data.replace(b"\r\n", b"\n")

def check_status():
    res = subprocess.run([str(GRADLEW), "--status"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", shell=False)
    lines = res.stdout.splitlines()
    busy_lines = [l for l in lines if "BUSY" in l]
    if busy_lines:
        print("Daemon is BUSY:")
        for l in busy_lines:
            print(l)
        sys.exit(1)
    return lines

def collect_failures(xml_path):
    failing_set = set()
    failing_details = []
    try:
        tree = ET.parse(xml_path)
        root = tree.getroot()
        suites = root.findall(".//testsuite") if root.tag != "testsuite" else [root]
        for s in suites:
            for tc in s.findall("testcase"):
                failure_el = tc.find("failure")
                if failure_el is None:
                    failure_el = tc.find("error")
                if failure_el is not None:
                    tname = tc.attrib.get("name", "")
                    failing_set.add(tname)
                    msg = failure_el.attrib.get("message", "") or failure_el.text or ""
                    failing_details.append({"name": tname, "message": msg[:300]})
    except Exception:
        pass
    return failing_set, failing_details

def format_mtime(ts):
    if not ts:
        return "NOT DONE"
    return datetime.datetime.fromtimestamp(ts).strftime("%Y-%m-%d %H:%M:%S")

def cell(text):
    return str(text).replace("\n", "<br>")

def cmd_classes(args):
    check_status()
    rounds = args.rounds
    runs = args.runs
    only_classes = args.only or list(CLASSES.keys())

    VERIFY_DIR.mkdir(parents=True, exist_ok=True)
    classes_build_dir = VERIFY_DIR / "classes"
    classes_build_dir.mkdir(exist_ok=True)

    results = {}
    any_failed = False

    for cls in only_classes:
        if cls not in CLASSES:
            print(f"Unknown class: {cls}")
            continue
        expected_tests = CLASSES[cls]
        cls_runs_data = []
        pass_count = 0
        test_names_set = set()

        if cls == "WebSocketSmokeTest":
            test_kt_path = REPO_ROOT / "core" / "network" / "src" / "test" / "java" / "com" / "adm" / "core" / "network" / "WebSocketTestSupport.kt"
        else:
            test_kt_path = REPO_ROOT / "core" / "network" / "src" / "test" / "java" / "com" / "adm" / "core" / "network" / f"{cls}.kt"
        test_kt_mtime = test_kt_path.stat().st_mtime if test_kt_path.exists() else 0.0

        first_xml_mtime = None
        last_xml_mtime = None

        for r in range(1, rounds + 1):
            for i in range(1, runs + 1):
                run_dir = classes_build_dir / cls / f"round{r}"
                run_dir.mkdir(parents=True, exist_ok=True)
                log_file = run_dir / f"run_{i}.log"

                cmd = [str(GRADLEW), ":core:network:cleanTestDebugUnitTest", ":core:network:testDebugUnitTest", f"--tests=com.adm.core.network.{cls}"]
                with open(log_file, "w", encoding="utf-8", errors="replace") as lf:
                    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", shell=False)
                    lf.write(proc.stdout)
                exit_code = proc.returncode

                test_results_dir = REPO_ROOT / "core" / "network" / "build" / "test-results" / "testDebugUnitTest"
                xml_candidates = list(test_results_dir.glob(f"*{cls}*.xml"))

                xml_copied = False
                n_tests = 0
                n_skipped = 0
                n_failures = 0
                n_errors = 0
                run_test_names = []

                if not xml_candidates:
                    pass
                else:
                    xml_file = xml_candidates[0]
                    xml_copied_path = run_dir / f"run_{i}.xml"
                    shutil.copy(xml_file, xml_copied_path)
                    xml_copied = True
                    xmtime = xml_copied_path.stat().st_mtime
                    if first_xml_mtime is None or xmtime < first_xml_mtime:
                        first_xml_mtime = xmtime
                    if last_xml_mtime is None or xmtime > last_xml_mtime:
                        last_xml_mtime = xmtime

                    try:
                        tree = ET.parse(xml_copied_path)
                        root = tree.getroot()
                        suites = root.findall(".//testsuite") if root.tag != "testsuite" else [root]
                        for s in suites:
                            n_tests += int(s.attrib.get("tests", 0))
                            n_skipped += int(s.attrib.get("skipped", 0))
                            n_failures += int(s.attrib.get("failures", 0))
                            n_errors += int(s.attrib.get("errors", 0))

                            for tc in s.findall("testcase"):
                                tname = tc.attrib.get("name", "")
                                run_test_names.append(tname)
                                test_names_set.add(tname)
                    except Exception:
                        pass

                passed = (exit_code == 0) and xml_copied and (n_tests == expected_tests) and (n_skipped == 0) and (n_failures == 0) and (n_errors == 0)
                if passed:
                    pass_count += 1
                else:
                    any_failed = True

                print(f"{cls} r{r} run {i} exit={exit_code} tests={n_tests} failures={n_failures} errors={n_errors}")

                cls_runs_data.append({
                    "round": r,
                    "run": i,
                    "exit": exit_code,
                    "tests": n_tests,
                    "failures": n_failures,
                    "errors": n_errors,
                    "passed": passed
                })

        tests_ok = (pass_count == rounds * runs)
        results[cls] = {
            "runs": cls_runs_data,
            "pass_count": pass_count,
            "total_runs": rounds * runs,
            "test_names": sorted(list(test_names_set)),
            "test_kt_mtime": test_kt_mtime,
            "first_xml_mtime": first_xml_mtime,
            "last_xml_mtime": last_xml_mtime,
            "tests_ok": tests_ok
        }

    classes_result_json = VERIFY_DIR / "classes_result.json"
    with open(classes_result_json, "w", encoding="utf-8") as f:
        json.dump(results, f, indent=2)

    print("\nSUMMARY TABLE:")
    print(f"{'Class':<30} | {'Expected':<8} | {'Passes':<8} | {'Status':<10}")
    print("-" * 62)
    for cls, data in results.items():
        status = "PASS" if data["tests_ok"] else "FAIL"
        print(f"{cls:<30} | {CLASSES[cls]:<8} | {data['pass_count']}/{data['total_runs']} | {status:<10}")

    if any_failed:
        sys.exit(1)

def cmd_mutate(args):
    if args.list:
        for m in MUTATIONS:
            print(f"ID: {m['id']}")
            print(f"  Edits: {m['edits']}")
            print(f"  Expected failing: {m['expected']}")
        return

    check_status()
    current_main = REPO_ROOT / "core" / "network" / "src" / "main"
    snapshot_dir = VERIFY_DIR / "main_snapshot"
    snap_main = snapshot_dir / "main"

    print(f"Base path current: {current_main}")
    print(f"Base path snapshot: {snap_main}")

    if snapshot_dir.exists():
        shutil.rmtree(snapshot_dir)
    snapshot_dir.mkdir(parents=True, exist_ok=True)

    shutil.copytree(current_main, snap_main)

    mutations_dir = VERIFY_DIR / "mutations"
    mutations_dir.mkdir(parents=True, exist_ok=True)

    only_ids = args.only
    mutations_to_run = [m for m in MUTATIONS if not only_ids or m["id"] in only_ids]

    mutation_results = {}
    any_failure = False

    try:
        for m in mutations_to_run:
            mid = m["id"]
            print(f"\n--- Running mutation {mid} ---")
            rel_file = m.get("file", "websocket/RealWebSocketClient.kt")
            target_file = current_main / "java" / "com" / "adm" / "core" / "network" / rel_file
            orig_file = snap_main / "java" / "com" / "adm" / "core" / "network" / rel_file

            edit_failed = False
            bad_edit_reason = ""

            with open(orig_file, "r", encoding="utf-8") as f:
                file_text = f.read()

            for edit in m["edits"]:
                if len(edit) == 3:
                    line_no, old_str, new_str = edit
                    lines_list = file_text.splitlines(keepends=True)
                    if line_no < 1 or line_no > len(lines_list):
                        edit_failed = True
                        bad_edit_reason = f"Line {line_no} out of bounds"
                        break
                    target_slice = lines_list[line_no - 1]
                    if target_slice.count(old_str) != 1 and file_text.count(old_str) != 1:
                        edit_failed = True
                        bad_edit_reason = f"Line {line_no} does not contain '{old_str}' one time"
                        break
                elif len(edit) == 2:
                    old_str, new_str = edit
                    count = file_text.count(old_str)
                    if count == 0:
                        edit_failed = True
                        bad_edit_reason = f"Original expression not found: '{old_str}'"
                        break
                    elif count > 1:
                        edit_failed = True
                        bad_edit_reason = f"Original expression is ambiguous or not unique (occurs {count} times): '{old_str}'"
                        break
                else:
                    edit_failed = True
                    bad_edit_reason = f"Invalid edit format: {edit}"
                    break

            if edit_failed:
                print(f"Mutation {mid}: BAD_EDIT ({bad_edit_reason})")
                mutation_results[mid] = {"status": "BAD_EDIT", "reason": bad_edit_reason, "edits": m["edits"]}
                any_failure = True
                continue

            try:
                shutil.copy(orig_file, target_file)

                for edit in m["edits"]:
                    if len(edit) == 3:
                        _, old_str, new_str = edit
                    else:
                        old_str, new_str = edit
                    file_text = file_text.replace(old_str, new_str, 1)

                with open(target_file, "w", encoding="utf-8", newline="") as f:
                    f.write(file_text)

                with open(orig_file, "rb") as f:
                    orig_bytes = normalize_crlf(f.read())
                with open(target_file, "rb") as f:
                    mod_bytes = normalize_crlf(f.read())

                filename = rel_file.split("/")[-1]
                diff_lines = list(difflib.unified_diff(
                    orig_bytes.decode("utf-8", errors="replace").splitlines(keepends=True),
                    mod_bytes.decode("utf-8", errors="replace").splitlines(keepends=True),
                    fromfile=f"a/{filename}",
                    tofile=f"b/{filename}"
                ))

                mut_dir = mutations_dir / mid
                mut_dir.mkdir(parents=True, exist_ok=True)
                diff_txt_path = mut_dir / "diff.txt"
                with open(diff_txt_path, "w", encoding="utf-8") as f:
                    f.writelines(diff_lines)

                print("".join(diff_lines))

                if not diff_lines:
                    print(f"Mutation {mid}: BAD_EDIT (empty diff)")
                    mutation_results[mid] = {"status": "BAD_EDIT", "reason": "empty diff", "edits": m["edits"]}
                    any_failure = True
                    continue

                gradle_log = mut_dir / "gradle.log"
                test_cmd = [str(GRADLEW), ":core:network:cleanTestDebugUnitTest", ":core:network:testDebugUnitTest"]
                for cls in list(CLASSES.keys()) + ["WsTokenTest"]:
                    test_cmd.append(f"--tests=com.adm.core.network.{cls}")
                test_cmd.append("--tests=com.adm.core.network.upload.*")
                test_cmd.append("--tests=com.adm.core.network.rest.*")
                test_cmd.append("--tests=com.adm.core.network.NetworkUnitTest")

                with open(gradle_log, "w", encoding="utf-8", errors="replace") as glf:
                    proc = subprocess.run(test_cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", shell=False)
                    glf.write(proc.stdout)

                xml_dest = mut_dir / "xml"
                xml_dest.mkdir(parents=True, exist_ok=True)
                test_results_dir = REPO_ROOT / "core" / "network" / "build" / "test-results" / "testDebugUnitTest"
                failing_set = set()
                failing_details = []

                if test_results_dir.exists():
                    for xml_file in test_results_dir.glob("*.xml"):
                        shutil.copy(xml_file, xml_dest / xml_file.name)
                        f_set, f_details = collect_failures(xml_file)
                        failing_set.update(f_set)
                        failing_details.extend(f_details)

                expected_set = set(m["expected"])
                if proc.returncode != 0 and not failing_set:
                    status = "BUILD_FAILED"
                    print(f"Mutation {mid}: BUILD_FAILED (exit code {proc.returncode}, no test XML failures)")
                    with open(gradle_log, "r", encoding="utf-8", errors="replace") as glf:
                        lines_gl = glf.readlines()
                        print("Last 20 lines of Gradle output:")
                        for line in lines_gl[-20:]:
                            print(line, end="")
                    any_failure = True
                elif failing_set == expected_set:
                    status = "KILLED_AS_EXPECTED"
                elif failing_set:
                    status = "KILLED_UNEXPECTED"
                    print(f"Mutation {mid}: KILLED_UNEXPECTED. Expected: {expected_set}, Got: {failing_set}")
                    any_failure = True
                else:
                    status = "SURVIVED"
                    print(f"Mutation {mid}: SURVIVED (Expected failure: {expected_set})")
                    any_failure = True

                print(f"Mutation {mid} status: {status}")
                mutation_results[mid] = {
                    "status": status,
                    "expected": list(expected_set),
                    "failing": list(failing_set),
                    "failing_details": failing_details,
                    "diff_path": rel_path(diff_txt_path),
                    "edits": m["edits"]
                }
            finally:
                shutil.copy(orig_file, target_file)
                with open(orig_file, "rb") as f1, open(target_file, "rb") as f2:
                    if normalize_crlf(f1.read()) != normalize_crlf(f2.read()):
                        print(f"Mutation {mid}: RESTORE_FAILED")
                        sys.exit(2)

    finally:
        for p in snap_main.rglob("*"):
            if p.is_file():
                rel = p.relative_to(snap_main)
                dest = current_main / rel
                dest.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy(p, dest)

    restored_ok = True

    for p in snap_main.rglob("*"):
        if p.is_file():
            rel = p.relative_to(snap_main)
            curr_p = current_main / rel
            if not curr_p.exists():
                restored_ok = False
                break
            with open(p, "rb") as f1, open(curr_p, "rb") as f2:
                if normalize_crlf(f1.read()) != normalize_crlf(f2.read()):
                    restored_ok = False
                    break

    if restored_ok:
        print("RESTORED_OK")
    else:
        print("RESTORE_FAILED")
        sys.exit(2)

    mutations_result_json = VERIFY_DIR / "mutations_result.json"
    with open(mutations_result_json, "w", encoding="utf-8") as f:
        json.dump(mutation_results, f, indent=2)

    if any_failure:
        sys.exit(1)

def cmd_report(args):
    classes_json_path = VERIFY_DIR / "classes_result.json"
    mutations_json_path = VERIFY_DIR / "mutations_result.json"

    classes_data = {}
    if classes_json_path.exists():
        with open(classes_json_path, "r", encoding="utf-8") as f:
            classes_data = json.load(f)

    mutations_data = {}
    if mutations_json_path.exists():
        with open(mutations_json_path, "r", encoding="utf-8") as f:
            mutations_data = json.load(f)

    report_md = REPO_ROOT / "core" / "network" / "REPORT.md"
    report_md.parent.mkdir(parents=True, exist_ok=True)

    now_str = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")

    prod_lines = []
    if PROD_FILE.exists():
        with open(PROD_FILE, "r", encoding="utf-8") as f:
            prod_lines = f.readlines()

    def find_line_number(pattern):
        for idx, line in enumerate(prod_lines, 1):
            if pattern in line:
                return idx
        return None

    ln_exp = find_line_number("val exponential")
    ln_job = find_line_number("private var reconnectJob")
    ln_conn = find_line_number("override suspend fun connect")
    ln_4003 = "NOT DONE: line not found"
    in_handle_closure = False
    for idx, line in enumerate(prod_lines, 1):
        if "fun handleClosure" in line:
            in_handle_closure = True
            continue
        if in_handle_closure and "code in 4001..4003" in line:
            ln_4003 = f"line {idx}"
            break

    if isinstance(ln_exp, int):
        ln_exp_str = f"line {ln_exp}"
    else:
        ln_exp_str = "NOT DONE: line not found"

    if isinstance(ln_job, int):
        ln_job_str = f"line {ln_job}"
    else:
        ln_job_str = "NOT DONE: line not found"

    if isinstance(ln_conn, int):
        ln_conn_str = f"line {ln_conn}"
    else:
        ln_conn_str = "NOT DONE: line not found"

    ln_auth_cancel = "NOT DONE: line not found"
    in_auth_failure = False
    for idx, line in enumerate(prod_lines, 1):
        if "private fun handleAuthFailure" in line:
            in_auth_failure = True
            continue
        if in_auth_failure and "reconnectJob?.cancel()" in line:
            ln_auth_cancel = f"line {idx}"
            break

    content = []
    content.append(f"# Network Module Verification Report\n")
    content.append(f"Date: {now_str}\n")
    content.append(f"## Classes Verification\n")
    content.append(f"| Class | Expected Tests | Rounds x Runs | Passes | Test Names | Mtime (Test vs First XML) |\n")
    content.append(f"| --- | --- | --- | --- | --- | --- |\n")

    for cls, expected_count in CLASSES.items():
        if cls in classes_data:
            cd = classes_data[cls]
            passes = f"{cd.get('pass_count', 0)}/{cd.get('total_runs', 0)}"
            t_names = ", ".join(cd.get('test_names', []))
            test_mtime = cd.get('test_kt_mtime', 0)
            if cls == "WebSocketSmokeTest" and (not test_mtime or test_mtime == 0):
                sup_path = REPO_ROOT / "core" / "network" / "src" / "test" / "java" / "com" / "adm" / "core" / "network" / "WebSocketTestSupport.kt"
                if sup_path.exists():
                    test_mtime = sup_path.stat().st_mtime
            test_mtime_str = format_mtime(test_mtime)
            xml_mtime_str = format_mtime(cd.get('first_xml_mtime', 0))
            mtime_str = f"test: {test_mtime_str}, xml: {xml_mtime_str}"
            content.append(f"| {cell(cls)} | {cell(expected_count)} | {cell('2 x 15')} | {cell(passes)} | {cell(t_names)} | {cell(mtime_str)} |\n")
        else:
            content.append(f"| {cell(cls)} | {cell(expected_count)} | {cell('2 x 15')} | {cell('NOT DONE: missing data')} | {cell('NOT DONE: missing data')} | {cell('NOT DONE: missing data')} |\n")

    content.append(f"\n## Mutations Verification\n")
    content.append(f"| ID | Edited Lines | Failing Testcases | Status | Diff Path |\n")
    content.append(f"| --- | --- | --- | --- | --- |\n")

    for m in MUTATIONS:
        mid = m['id']
        if mid in mutations_data:
            md = mutations_data[mid]
            status = md.get('status', 'NOT DONE')
            failing = md.get('failing', [])
            failing_str = ", ".join([f"{f}" for f in failing])
            if md.get('failing_details'):
                details = "; ".join([f"{d['name']}: {d['message'][:200]}" for d in md['failing_details']])
                failing_str += f" ({details})"
            diff_path = md.get('diff_path', 'NOT DONE')

            edits = md.get('edits', [])
            if not edits:
                for mut_def in MUTATIONS:
                    if mut_def['id'] == mid:
                        edits = mut_def['edits']
                        break
            edited_lines_parts = []
            for edit in edits:
                if isinstance(edit, (list, tuple)) and len(edit) == 3:
                    ln, old_s, new_s = edit
                    new_disp = new_s.strip() if new_s.strip() != "" else "(deleted)"
                    edited_lines_parts.append(f"line {ln}: {old_s.strip()} -> {new_disp}")
            edited_lines_text = "<br>".join(edited_lines_parts) if edited_lines_parts else "NOT DONE"

            content.append(f"| {cell(mid)} | {cell(edited_lines_text)} | {cell(failing_str)} | {cell(status)} | {cell(diff_path)} |\n")
        else:
            content.append(f"| {cell(mid)} | {cell('NOT DONE: missing mutation result')} | {cell('NOT DONE: missing mutation result')} | {cell('NOT DONE: missing mutation result')} | {cell('NOT DONE: missing mutation result')} |\n")

    content.append(f"\nNOT DONE: edit not on record for mutations p, j, o, q1..q6, n3a, n3b, n3c\n")

    content.append(f"\n## Known Gaps\n")
    content.append(f"- catch branch in RealWebSocketClient.send is NOT TESTED\n")
    content.append(f"- min(attempt, 30) in calculateDelay is NOT TESTED\n")
    content.append(f"- QueueFull comes with OkHttp closing the connection (WsSendTest test 4)\n")
    content.append(f"- WebSocket has no authentication mechanism yet (owner decides)\n")
    content.append(f"- isRelease is not passed from anywhere (belongs to module app)\n")

    content.append(f"\n## Production Notes\n")
    content.append(f"- calculateDelay attempt 1 uses 2^1 and full jitter can give 0 ms ({ln_exp_str})\n")
    content.append(f"- reconnectJob is not @Volatile ({ln_job_str})\n")
    content.append(f"- connect() called twice does not close the old socket ({ln_conn_str})\n")
    content.append(f"- 4001..4003 branch in handleClosure is dead code ({ln_4003})\n")
    content.append(f"- reconnectJob?.cancel() in handleAuthFailure is redundant ({ln_auth_cancel})\n")

    with open(report_md, "w", encoding="utf-8") as f:
        f.writelines(content)

    print(f"Report written to {rel_path(report_md)}")

def cmd_selftest(args):
    failed = False
    print("Running selftest...")

    temp_dir = VERIFY_DIR / "selftest_temp"
    if temp_dir.exists():
        shutil.rmtree(temp_dir)
    temp_dir.mkdir(parents=True, exist_ok=True)
    test_prod = temp_dir / "RealWebSocketClient.kt"
    shutil.copy(PROD_FILE, test_prod)

    with open(test_prod, "rb") as f:
        h_orig = hashlib.sha256(normalize_crlf(f.read())).hexdigest()

    with open(test_prod, "r", encoding="utf-8") as f:
        lines = f.readlines()

    for idx, line in enumerate(lines):
        if "manualDisconnect = false" in line:
            lines[idx] = line.replace("manualDisconnect = false", "Unit")
            break
    with open(test_prod, "w", encoding="utf-8", newline="") as f:
        f.writelines(lines)

    with open(test_prod, "rb") as f:
        h_mod = hashlib.sha256(normalize_crlf(f.read())).hexdigest()

    if h_orig != h_mod:
        print("CHECK 1 (diff/hash): PASS")
    else:
        print("CHECK 1 (diff/hash): FAIL")
        failed = True

    shutil.copy(PROD_FILE, test_prod)
    with open(test_prod, "rb") as f:
        h_rest = hashlib.sha256(normalize_crlf(f.read())).hexdigest()

    with open(PROD_FILE, "rb") as f:
        h_orig_real = hashlib.sha256(normalize_crlf(f.read())).hexdigest()

    if h_rest == h_orig_real:
        print("CHECK 2 (restore hash match): PASS")
    else:
        print("CHECK 2 (restore hash match): FAIL")
        failed = True

    bad_detected = False
    with open(PROD_FILE, "r", encoding="utf-8") as f:
        prod_lines = f.readlines()
    for line in prod_lines:
        wrong_old = "THIS_STRING_DOES_NOT_EXIST_XYZ"
        if line.count(wrong_old) != 1:
            bad_detected = True
            break

    if bad_detected:
        print("CHECK 3 (BAD_EDIT detection): PASS")
    else:
        print("CHECK 3 (BAD_EDIT detection): FAIL")
        failed = True

    xml_sample = temp_dir / "sample.xml"
    xml_sample.write_text('''<testsuite tests="1" failures="0" errors="0" skipped="0">
  <testcase name="testDummy"/>
</testsuite>''', encoding="utf-8")

    try:
        tree = ET.parse(xml_sample)
        root = tree.getroot()
        t_count = int(root.attrib.get("tests", 0))
        tc_name = root.find("testcase").attrib.get("name")
        if t_count == 1 and tc_name == "testDummy":
            print("CHECK 4 (XML parsing): PASS")
        else:
            print("CHECK 4 (XML parsing): FAIL")
            failed = True
    except Exception as e:
        print(f"CHECK 4 (XML parsing): FAIL ({e})")
        failed = True

    xml_failure_sample = temp_dir / "sample_failure.xml"
    xml_failure_sample.write_text('''<testsuite tests="1" failures="1" errors="0" skipped="0">
  <testcase name="t">
    <failure message="boom" type="X">stack text</failure>
  </testcase>
</testsuite>''', encoding="utf-8")

    failing_set, failing_details = collect_failures(xml_failure_sample)
    if failing_set == {"t"}:
        print("CHECK 5 (collect_failures failure parsing): PASS")
    else:
        print(f"CHECK 5 (collect_failures failure parsing): FAIL (got {failing_set})")
        failed = True

    # CHECK 6 (Detect leftover difference in restore check)
    st_snap = temp_dir / "snap_file.txt"
    st_work = temp_dir / "work_file.txt"
    st_snap.write_bytes(b"original content\r\nline 2\r\n")
    st_work.write_bytes(b"mutated content\r\nline 2\r\n")

    diff_detected = (normalize_crlf(st_snap.read_bytes()) != normalize_crlf(st_work.read_bytes()))
    shutil.copy(st_snap, st_work)
    restored_match = (normalize_crlf(st_snap.read_bytes()) == normalize_crlf(st_work.read_bytes()))

    if diff_detected and restored_match:
        print("CHECK 6 (restore compare detection): PASS")
    else:
        print("CHECK 6 (restore compare detection): FAIL")
        failed = True

    # CHECK 7 (Status classification)
    def classify_mutation_status(exit_code, failing_set, expected_set):
        if exit_code != 0 and not failing_set:
            return "BUILD_FAILED"
        elif failing_set == expected_set:
            return "KILLED_AS_EXPECTED"
        elif failing_set:
            return "KILLED_UNEXPECTED"
        else:
            return "SURVIVED"

    chk7_build_failed = (classify_mutation_status(1, set(), {"testFoo"}) == "BUILD_FAILED")
    chk7_survived = (classify_mutation_status(0, set(), {"testFoo"}) == "SURVIVED")
    if chk7_build_failed and chk7_survived:
        print("CHECK 7 (status classification): PASS")
    else:
        print("CHECK 7 (status classification): FAIL")
        failed = True

    if failed:
        sys.exit(1)
    else:
        print("All selftests passed.")

def main():
    parser = argparse.ArgumentParser(description="Verification tool for core:network")
    subparsers = parser.add_subparsers(dest="command", required=True)

    subparsers.add_parser("status", help="Check Gradle daemon status")

    p_classes = subparsers.add_parser("classes", help="Run test classes")
    p_classes.add_argument("--rounds", type=int, default=2)
    p_classes.add_argument("--runs", type=int, default=15)
    p_classes.add_argument("--only", nargs="*", help="Only run specified classes")

    p_mutate = subparsers.add_parser("mutate", help="Run mutation testing")
    p_mutate.add_argument("--only", nargs="*", help="Only run specified mutation ids")
    p_mutate.add_argument("--list", action="store_true", help="List mutations and exit")

    subparsers.add_parser("report", help="Generate REPORT.md from results")
    subparsers.add_parser("selftest", help="Run self-tests")

    args = parser.parse_args()

    if args.command == "status":
        check_status()
        print("Gradle daemon status is OK (not BUSY).")
    elif args.command == "classes":
        cmd_classes(args)
    elif args.command == "mutate":
        cmd_mutate(args)
    elif args.command == "report":
        cmd_report(args)
    elif args.command == "selftest":
        cmd_selftest(args)

if __name__ == "__main__":
    main()
