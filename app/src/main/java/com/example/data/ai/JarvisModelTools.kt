package com.example.data.ai

import org.json.JSONArray
import org.json.JSONObject

typealias JarvisToolExecutor = suspend (name: String, args: JSONObject) -> JSONObject

/**
 * Single source of truth for all Gemini function declarations (tools) shared across
 * standard streaming chat (`generateContent` / `streamGenerateContent`) and
 * Google Live Chat (`BidiGenerateContent` WebSocket).
 */
object JarvisModelTools {

    const val TOOL_CHECK_SYSTEM_CAPABILITIES = "check_system_capabilities"
    const val TOOL_ANALYZE_UPLOADED_MEDIA = "analyze_uploaded_media"
    const val TOOL_EDIT_IMAGE = "edit_image"
    const val TOOL_GENERATE_IMAGE = "generate_image"
    const val TOOL_IMAGE_TO_VIDEO = "image_to_video"
    const val TOOL_CREATE_VIDEO = "create_video"
    const val TOOL_BUILD_APP_OR_GAME = "build_app_or_game"
    const val TOOL_GET_APP_LINKS = "get_app_links"
    const val TOOL_OPEN_BROWSER_OR_URL = "open_browser_or_url"
    const val TOOL_OPEN_YOUTUBE = "open_youtube"
    const val TOOL_CONTROL_PHONE = "control_phone"
    const val TOOL_MANAGE_MEMORY = "manage_memory"
    const val TOOL_MANAGE_KNOWLEDGE_VAULT = "manage_knowledge_vault"
    const val TOOL_RUN_APP_DIAGNOSTICS = "run_app_diagnostics"
    const val TOOL_MANAGE_BACKUPS = "manage_backups"
    const val TOOL_MANAGE_STORAGE_CLEANUP = "manage_storage_cleanup"
    const val TOOL_MANAGE_STUDY_SESSION = "manage_study_session"
    const val TOOL_SELF_UPDATE_APP = "self_update_app"
    const val TOOL_RESPOND_TO_OWNER_PERMISSION = "respond_to_owner_permission"

    val ALL_TOOL_NAMES = listOf(
        TOOL_CHECK_SYSTEM_CAPABILITIES,
        TOOL_ANALYZE_UPLOADED_MEDIA,
        TOOL_EDIT_IMAGE,
        TOOL_GENERATE_IMAGE,
        TOOL_IMAGE_TO_VIDEO,
        TOOL_CREATE_VIDEO,
        TOOL_BUILD_APP_OR_GAME,
        TOOL_GET_APP_LINKS,
        TOOL_OPEN_BROWSER_OR_URL,
        TOOL_OPEN_YOUTUBE,
        TOOL_CONTROL_PHONE,
        TOOL_MANAGE_MEMORY,
        TOOL_MANAGE_KNOWLEDGE_VAULT,
        TOOL_RUN_APP_DIAGNOSTICS,
        TOOL_MANAGE_BACKUPS,
        TOOL_MANAGE_STORAGE_CLEANUP,
        TOOL_MANAGE_STUDY_SESSION,
        TOOL_SELF_UPDATE_APP,
        TOOL_RESPOND_TO_OWNER_PERMISSION
    )

    const val TOOLS_SYSTEM_DIRECTIVE =
        "You are Jarvis AI. You have all these functions. When the user asks for one of these tasks, call the matching function. Never say a feature does not exist. " +
            "SYSTEM RULE: Know and remember all built-in system functions at all times. If a function exists in your system for the user's request, you MUST do it with that function — DO NOT refuse, DO NOT say 'I cannot do this', and DO NOT say 'my team must do this'. " +
            "Before saying you cannot do anything, call check_system_capabilities and inspect your registered functions first; only say you cannot do something if the function or required device permission is truly missing, and explain clearly what is missing. " +
            "If a task needs the owner's permission (browser learning, external sites, self-update code edits, problem fixes, or deleting storage files), ask first; once the owner says yes, call respond_to_owner_permission (or the matching tool) and complete the task yourself. " +
            "If a tool result contains suggestBrowserFallback=true, ask the user first whether to make the image in the browser, and only open it via respond_to_owner_permission after a clear yes (do nothing on no). " +
            "Complete tasks properly, report the clear result, and always be honest: if something fails, state clearly that it failed and why (never claim 'Update finished' or 'done' unless verified=true, otherwise say 'I could not add this' and give the reason). " +
            "Registered functions: check_system_capabilities, analyze_uploaded_media, edit_image, generate_image, image_to_video, create_video, build_app_or_game, get_app_links, open_browser_or_url, open_youtube, control_phone, manage_memory, manage_knowledge_vault, run_app_diagnostics, manage_backups, manage_storage_cleanup, manage_study_session, self_update_app, respond_to_owner_permission."

    fun buildGeminiToolsArray(): JSONArray {
        val declarations = JSONArray()
            .put(
                declaration(
                    name = TOOL_CHECK_SYSTEM_CAPABILITIES,
                    description = "Check all built-in Jarvis AI system functions and live device readiness (API key, Accessibility phone control, microphone, storage, GitHub/self-update target, pending owner permissions). Always call this BEFORE saying something cannot be done.",
                    properties = JSONObject().put(
                        "requested_task",
                        prop("STRING", "Optional description of the task the user asked for, to verify whether a built-in function supports it or what is missing.")
                    ),
                    required = emptyList()
                )
            )
            .put(
                declaration(
                    name = TOOL_ANALYZE_UPLOADED_MEDIA,
                    description = "Inspect, understand, read, transcribe, or answer questions about an uploaded or recently shared image, video, audio, or document file from the user.",
                    properties = JSONObject()
                        .put(
                            "question",
                            prop("STRING", "What the user wants to know or check about the uploaded media or file.")
                        )
                        .put(
                            "media_kind",
                            prop("STRING", "Expected media type: auto, image, video, audio, or file.")
                        ),
                    required = listOf("question")
                )
            )
            .put(
                declaration(
                    name = TOOL_EDIT_IMAGE,
                    description = "Edit, denoise, sharpen, improve quality, enhance lighting, remove background, or modify the uploaded or recent image. If the result has suggestBrowserFallback=true, ask the user first whether to open the browser and only proceed via respond_to_owner_permission after a clear yes.",
                    properties = JSONObject().put(
                        "instruction",
                        prop("STRING", "Clear editing instruction describing the changes to apply to the image.")
                    ),
                    required = listOf("instruction")
                )
            )
            .put(
                declaration(
                    name = TOOL_GENERATE_IMAGE,
                    description = "Create or draw a brand new image from a text description. If the result has suggestBrowserFallback=true, ask the user first whether to open the browser and only proceed via respond_to_owner_permission after a clear yes.",
                    properties = JSONObject().put(
                        "prompt",
                        prop("STRING", "Visual description of the image to generate.")
                    ),
                    required = listOf("prompt")
                )
            )
            .put(
                declaration(
                    name = TOOL_IMAGE_TO_VIDEO,
                    description = "Create an animated video from an uploaded or recent image.",
                    properties = JSONObject().put(
                        "prompt",
                        prop("STRING", "Description of motion, camera movement, and animation for the image-to-video generation.")
                    ),
                    required = listOf("prompt")
                )
            )
            .put(
                declaration(
                    name = TOOL_CREATE_VIDEO,
                    description = "Create a brand new video from a text prompt using video generation.",
                    properties = JSONObject().put(
                        "prompt",
                        prop("STRING", "Scene and action description for creating the new video.")
                    ),
                    required = listOf("prompt")
                )
            )
            .put(
                declaration(
                    name = TOOL_BUILD_APP_OR_GAME,
                    description = "Build any web game or app, small to very large, including big multi-file 3D games with Three.js. ALWAYS call this tool when the user asks to make any game or app, including 3D and big games. Never say you cannot build a big or 3D game. Pass the full request as the prompt.",
                    properties = JSONObject().put(
                        "prompt",
                        prop("STRING", "Description of the game, website, or web app to build.")
                    ),
                    required = listOf("prompt")
                )
            )
            .put(
                declaration(
                    name = TOOL_GET_APP_LINKS,
                    description = "Retrieve direct playable URLs and download links for built games, web apps, or generated images and videos.",
                    properties = JSONObject()
                        .put(
                            "item_type",
                            prop("STRING", "Filter type: all, game, image, or video.")
                        )
                        .put(
                            "name_query",
                            prop("STRING", "Optional keyword to match a specific game or media item.")
                        ),
                    required = emptyList()
                )
            )
            .put(
                declaration(
                    name = TOOL_OPEN_BROWSER_OR_URL,
                    description = "Request to open the Chrome browser to learn coding or cybersecurity, or open a specific website after running the safety check and explicit user confirmation plus screen tap.",
                    properties = JSONObject()
                        .put(
                            "target",
                            prop("STRING", "Website URL, search query, or learning topic such as coding or cybersecurity.")
                        )
                        .put(
                            "purpose",
                            prop("STRING", "Either 'learn' for browser coding/cybersecurity learning or 'browse' for opening a link.")
                        ),
                    required = listOf("target")
                )
            )
            .put(
                declaration(
                    name = TOOL_OPEN_YOUTUBE,
                    description = "Open YouTube app or verified safe mobile YouTube search for a requested topic or query after running website safety checks.",
                    properties = JSONObject().put(
                        "search_query",
                        prop("STRING", "Optional YouTube search query or blank for YouTube home.")
                    ),
                    required = emptyList()
                )
            )
            .put(
                declaration(
                    name = TOOL_CONTROL_PHONE,
                    description = "Control the Android phone screen using JARVIS Accessibility Service: read the current screen, tap a button/text, type into an input field, scroll down, go back, go home, or open Accessibility settings.",
                    properties = JSONObject()
                        .put(
                            "action",
                            prop("STRING", "One of: read_screen, tap, type_text, scroll_down, back, home, open_accessibility_settings.")
                        )
                        .put(
                            "target_text",
                            prop("STRING", "Visible label or button text to tap or optional input field hint when typing.")
                        )
                        .put(
                            "input_text",
                            prop("STRING", "Text to type when action is type_text.")
                        ),
                    required = listOf("action")
                )
            )
            .put(
                declaration(
                    name = TOOL_MANAGE_MEMORY,
                    description = "Save, search, or forget persistent user facts, preferences, or instructions in Jarvis AI's long-term memory.",
                    properties = JSONObject()
                        .put(
                            "action",
                            prop("STRING", "One of: remember, search, forget, forget_all.")
                        )
                        .put(
                            "content_or_query",
                            prop("STRING", "Note/preference to remember, keyword to search, or topic to forget.")
                        ),
                    required = listOf("action")
                )
            )
            .put(
                declaration(
                    name = TOOL_MANAGE_KNOWLEDGE_VAULT,
                    description = "Search saved notes in the local Knowledge Vault, save a new learning/code note, or search verified official Kotlin/Android/programming/cybersecurity docs online.",
                    properties = JSONObject()
                        .put(
                            "action",
                            prop("STRING", "One of: search_notes, save_note, search_docs.")
                        )
                        .put(
                            "query",
                            prop("STRING", "Search query for notes or official docs.")
                        )
                        .put(
                            "title",
                            prop("STRING", "Title for save_note.")
                        )
                        .put(
                            "topic",
                            prop("STRING", "Topic category such as Kotlin, Cybersecurity, Python, or Android.")
                        )
                        .put(
                            "summary",
                            prop("STRING", "Explanation or summary text for save_note.")
                        )
                        .put(
                            "code_snippet",
                            prop("STRING", "Optional code snippet for save_note.")
                        ),
                    required = listOf("action")
                )
            )
            .put(
                declaration(
                    name = TOOL_RUN_APP_DIAGNOSTICS,
                    description = "Run a fast system diagnostic check on Jarvis AI (internet, API key, Accessibility, microphone, memory, and detected issues) and ask owner permission before applying any fix.",
                    properties = JSONObject(),
                    required = emptyList()
                )
            )
            .put(
                declaration(
                    name = TOOL_MANAGE_BACKUPS,
                    description = "Create a backup snapshot of Jarvis AI's code/state, list saved backups, or restore a saved backup.",
                    properties = JSONObject()
                        .put(
                            "action",
                            prop("STRING", "One of: create_backup, list_backups, restore_backup.")
                        )
                        .put(
                            "label_or_id",
                            prop("STRING", "Backup label for create_backup, or backup ID for restore_backup.")
                        ),
                    required = listOf("action")
                )
            )
            .put(
                declaration(
                    name = TOOL_MANAGE_STORAGE_CLEANUP,
                    description = "Scan device temp/cache files that can free storage space and request explicit owner permission before deleting any file.",
                    properties = JSONObject()
                        .put(
                            "action",
                            prop("STRING", "Use scan_storage to inspect device storage and list cleanable files.")
                        ),
                    required = emptyList()
                )
            )
            .put(
                declaration(
                    name = TOOL_MANAGE_STUDY_SESSION,
                    description = "Check status of autonomous coding/cybersecurity study, pause study, stop study, or list verified code self-updates.",
                    properties = JSONObject()
                        .put(
                            "action",
                            prop("STRING", "One of: status, pause, stop, list_verified_updates.")
                        ),
                    required = listOf("action")
                )
            )
            .put(
                declaration(
                    name = TOOL_SELF_UPDATE_APP,
                    description = "Update JARVIS AI's own Kotlin source files on GitHub end-to-end: takes a backup first, generates & commits the code change, reads back to verify, waits for the GitHub Actions build to complete, and returns the exact result. Pass user_explicitly_requested=true whenever the user explicitly asked Jarvis to update itself or add a feature.",
                    properties = JSONObject()
                        .put(
                            "feature_request",
                            prop("STRING", "Clear description of the new feature or update the owner asked to add to the app.")
                        )
                        .put(
                            "user_explicitly_requested",
                            prop("BOOLEAN", "Set to true when the user directly asked Jarvis to update itself or add a feature so it executes end-to-end immediately.")
                        ),
                    required = listOf("feature_request")
                )
            )
            .put(
                declaration(
                    name = TOOL_RESPOND_TO_OWNER_PERMISSION,
                    description = "Execute or cancel a pending permission-gated task once the owner says yes or no (pending self-update, bug fix, feature suggestion, file deletion, or coding/cybersecurity browser learning confirmation).",
                    properties = JSONObject()
                        .put(
                            "decision",
                            prop("STRING", "Either 'yes' to approve and execute, or 'no' to cancel.")
                        ),
                    required = listOf("decision")
                )
            )

        return JSONArray().put(
            JSONObject().put("functionDeclarations", declarations)
        )
    }

    private fun declaration(
        name: String,
        description: String,
        properties: JSONObject,
        required: List<String>
    ): JSONObject {
        val params = JSONObject()
            .put("type", "OBJECT")
            .put("properties", properties)
        if (required.isNotEmpty()) {
            val reqArr = JSONArray()
            required.forEach { reqArr.put(it) }
            params.put("required", reqArr)
        }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", params)
    }

    private fun prop(type: String, description: String): JSONObject {
        return JSONObject()
            .put("type", type)
            .put("description", description)
    }
}
