# Phase 4: control tools, on-device approval, registered commands, notifications

Branch `phase4/control-and-commands`. Everything below fails closed. Control is off until the person turns it on.

## 1. Security model

### Two scopes
| Scope | Gives | How a client gets it |
|---|---|---|
| `phone:read` | read tools, `phone_list_commands`, `phone_get_notifications` | always part of a token (it is what authenticates `/mcp`) |
| `phone:control` | every tool that acts on the phone | the client must register with it, request it at `/oauth/authorize`, **and** the person must tick a separate, unticked-by-default box on the consent page |

- A client can only be granted scopes it registered for (`invalid_scope` otherwise).
- Without the box the token is read-only even if the client asked for control.
- `tools/list` hides control tools from tokens without `phone:control`; calling one anyway returns `insufficient_scope` without reaching the backend.

### ControlPolicy (before every action, and before every step of a command)
Checked in this order, first failure wins:
1. `paused`
2. `control_disabled` (the in-app switch "السماح بالتحكم", default off)
3. `insufficient_scope` (`phone:control` missing)
4. `ReadPolicy`: `unknown_foreground`, `self_app`, `sensitive_app`. For control the sensitive list is enforced even when the read guard is off; this app is always refused.
5. `WindowPolicy`: overlays, split screen, system UI, sensitive or own-app windows. Two exceptions for control only: this app's own `TYPE_ACCESSIBILITY_OVERLAY` window (the live indicator), and a visible keyboard (typing needs it). Reads (screenshots) keep refusing both.

After a human approval the policy runs again, and click/type re-check that the same node is still there (`window_changed`).

### Human approval (`ApprovalQueue`, `ApprovalGate`)
- Always required: `phone_open_url`, `phone_reply_notification`, every `ACT` command. Optional switch "طلب موافقة لكل فعل تحكم" extends it to every control action.
- A request holds id, client name, tool, target app, a sanitized summary (control characters removed, max 200 chars) and expires after 60 s (`approval_timeout`).
- Shown as a high-priority notification with "موافقة" / "رفض" (`PendingIntent.FLAG_IMMUTABLE`, receiver not exported) and as a dialog in `MainActivity`.
- At most one request waits at a time; another gets `approval_flood` (HTTP 429 for a single call).
- Pause, Revoke All, turning control off, or the indicator's Pause button cancel waiting requests (`approval_cancelled`).
- No tool argument can approve anything. `approved`, `auto_approve` and similar fields are ignored.

### Never logged
`OperationLog` stores tool name, client, and a short result. Typed text, URLs, notification text, reply text and command parameters are never logged. A command logs `cmd:<id>:<NAV|ACT>:steps=<done>/<total>:<status>`.

## 2. Tools

| Tool | Scope | Approval | Refusals (reason codes) |
|---|---|---|---|
| `phone_status`, `phone_get_tree`, `phone_screenshot`, `phone_list_apps` | read | no | as in phase 2/3 (`phone_get_tree` now includes `node_id` per node) |
| `phone_list_commands` | read | no | `paused` |
| `phone_get_notifications` | read | no | `paused`, `notification_bridge_disabled` |
| `phone_click` | control | only with "approve every action" | ControlPolicy reasons, `ambiguous_match`, `element_not_found`, `stale_node`, `invalid_arguments`, `layout_direction_required`, `layout_direction_mismatch`, `window_changed` |
| `phone_type` | control | only with "approve every action" | as click, plus `password_field_refused` (password or OTP/PIN/CVV field), `invalid_value` |
| `phone_scroll` | control | only with "approve every action" | ControlPolicy reasons, `invalid_arguments`, `gesture_failed` |
| `phone_global_action` | control | only with "approve every action" | `action_not_allowed` (only `back`, `home`, `recents`) |
| `phone_open_app` | control | only with "approve every action" | `invalid_package`, `self_app`, `sensitive_app`, `unknown_package` |
| `phone_open_url` | control | **always** | `invalid_url`, `scheme_not_allowed`, `credentials_in_url`, `local_address_not_allowed`, approval reasons |
| `phone_wait` | control | only with "approve every action" | `invalid_ms` (100..5000) |
| `phone_run_command` | control | **always for ACT**, no for NAV | `unknown_command`, `map_version_mismatch`, `invalid_params`, `ambiguous_match`, `unexpected_screen`, `unknown_screen`, `unexpected_app`, `expected_screen_not_reached`, `command_timeout`, ControlPolicy reasons |
| `phone_reply_notification` | control | **always** | `notification_bridge_disabled`, `notification_not_found`, `no_reply_action`, `self_app`, `sensitive_app`, `invalid_value` |

`phone_click` selectors: exactly one of `node_id`, `resource_id`, `text`, `description`, or `x`+`y` (0..1) with `layout_direction`. Text matching is exact (trimmed, case-insensitive); a matching label inside a clickable row clicks the row. `ACTION_CLICK` is tried first; a gesture tap is the fallback.

`SafeUrlPolicy`: https only; rejects `javascript:`, `file:`, `content:`, `intent:`, `tel:`, `sms:`, `data:`, `http:` and any other scheme, credentials in the URL, `localhost` and `*.local`, loopback, private, link-local and CGNAT addresses, and numeric obfuscations such as `2130706433` or `0x7f.0.0.1`. No DNS lookup is made, so a public name that resolves to a local address is not caught.

Accessibility config: `canPerformGestures="true"` (swipe and tap fallback only). The manifest uses `<queries>` for launcher apps; there is no `QUERY_ALL_PACKAGES`. `allowBackup` stays `false`.

Live indicator: with the "control indicator" switch on, a `TYPE_ACCESSIBILITY_OVERLAY` bar shows the running tool and a Pause button. If the device does not expose that overlay's root node, its package is unknown and control is refused (fail closed); turn the indicator off in that case.

## 3. Command map (`assets/maps/*.json`, JSON only)

```json
{
  "schema_version": 1,
  "map_version": "0.1.0",
  "package": "com.android.settings",
  "target_version_codes": [34, 35, 36],
  "layout_direction": "ltr",
  "screens": [
    {
      "id": "settings_home",
      "anchors": [ { "resource_id": "optional", "texts": ["Search settings", "البحث في الإعدادات"] } ],
      "elements": [
        { "id": "network_item", "semantic_type": "list_item", "resource_id": "optional",
          "aliases": ["Network & internet", "الشبكة والإنترنت"], "relative_center": [0.5, 0.32] }
      ]
    }
  ],
  "operations": [
    {
      "id": "open_network_settings",
      "description_ar": "فتح إعدادات الشبكة والإنترنت",
      "type": "NAV",
      "requires_approval": false,
      "params": [],
      "steps": [
        { "action": "launch", "expected_screen": "settings_home", "timeout_ms": 4000 },
        { "action": "tap", "screen": "settings_home", "element": "network_item", "expected_screen": "network_internet" }
      ]
    }
  ]
}
```

Rules enforced by `CommandMapParser`:
- `schema_version` must be 1 (`unsupported_schema_version`). `target_version_codes` is a non-empty list; the executor refuses when the installed version code is unknown or not listed (`map_version_mismatch`).
- Every screen has 1..10 anchors; an anchor is a `resource_id` or a list of texts (any text or description match). A screen is identified only when exactly one screen has all anchors present.
- `semantic_type`: `button`, `list_item`, `tab`, `switch`, `checkbox`, `text_field`, `link`, `other`.
- `type` is `NAV` or `ACT`. `ACT` is always approved by a person: omitting `requires_approval` means true, `false` rejects the map (`act_requires_approval`). `NAV` cannot contain `type` steps.
- Steps: `launch` (only the map's own package), `tap`, `type` (`param` or literal `text`), `scroll`, `wait` (100..5000 ms). `expected_screen` and `timeout_ms` (500..10000) verify the result.
- Maps for this app or for sensitive apps are rejected. Limits: 256 KB, 50 screens, 100 operations, 50 steps.

Execution (`CommandExecutor`):
1. ControlPolicy before every step; approval once before the first step of an approved command.
2. Element: `resource_id` first, then `aliases` against text and content description. More than one distinct target is `ambiguous_match`.
3. `relative_center` is used only if nothing matched, the map's `layout_direction` equals the screen's, and the current screen was identified by its anchors.
4. After a step with `expected_screen` the screen is polled until it matches or `timeout_ms` passes; otherwise the run stops (`expected_screen_not_reached`) and reports the step. Total run time is capped at 60 s.

`assets/maps/android_settings.json` is a small NAV reference map. Its anchors, aliases and version codes were written from general knowledge of AOSP Settings and were **not** checked on a device; treat it as a test fixture until it has been.

## 4. Notification bridge (opt-in)

`NotificationBridgeService` is a `NotificationListenerService`. Android binds it only after the person grants notification access in system settings (button in the app). `phone_get_notifications` drops this app and every sensitive app, and replaces a title or text that looks like a one-time code (OTP/PIN/CVV words, "رمز التحقق", or "code"/"رمز"/"كود" next to a 4-8 digit number) with `[محجوب]`. Redaction is heuristic and can miss codes. Replies go through the notification's `RemoteInput` action after approval.

## 5. Not verified on a device

Gestures and `ACTION_CLICK` fallbacks, the indicator overlay and its root package, notification approval buttons, `RemoteInput` replies, the notification listener, `getLaunchIntentForPackage` visibility, and the bundled Settings map. Everything with a JVM test is listed in the verification file.