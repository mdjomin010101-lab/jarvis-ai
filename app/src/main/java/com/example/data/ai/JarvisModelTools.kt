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

    const val TOOL_ANALYZE_UPLOADED_MEDIA = "analyze_uploaded_media"
    const val TOOL_EDIT_IMAGE = "edit_image"
    const val TOOL_GENERATE_IMAGE = "generate_image"
    const val TOOL_IMAGE_TO_VIDEO = "image_to_video"
    const val TOOL_CREATE_VIDEO = "create_video"
    const val TOOL_BUILD_APP_OR_GAME = "build_app_or_game"
    const val TOOL_GET_APP_LINKS = "get_app_links"
    const val TOOL_OPEN_BROWSER_OR_URL = "open_browser_or_url"
    const val TOOL_SELF_UPDATE_APP = "self_update_app"

    val ALL_TOOL_NAMES = listOf(
        TOOL_ANALYZE_UPLOADED_MEDIA,
        TOOL_EDIT_IMAGE,
        TOOL_GENERATE_IMAGE,
        TOOL_IMAGE_TO_VIDEO,
        TOOL_CREATE_VIDEO,
        TOOL_BUILD_APP_OR_GAME,
        TOOL_GET_APP_LINKS,
        TOOL_OPEN_BROWSER_OR_URL,
        TOOL_SELF_UPDATE_APP
    )

    const val TOOLS_SYSTEM_DIRECTIVE =
        "You have all these functions. When the user asks for one of these tasks, call the matching function. Never say a feature does not exist. " +
            "For any request to update the app or add new features/functions, you MUST call self_update_app — never claim 'Update finished' or 'done' unless verified=true, otherwise say 'I could not add this' and give the reason. " +
            "Registered functions: analyze_uploaded_media, edit_image, generate_image, image_to_video, create_video, build_app_or_game, get_app_links, open_browser_or_url, self_update_app."

    fun buildGeminiToolsArray(): JSONArray {
        val declarations = JSONArray()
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
                    description = "Edit, denoise, sharpen, improve quality, enhance lighting, remove background, or modify the uploaded or recent image.",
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
                    description = "Create or draw a brand new image from a text description.",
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
                    description = "Build a playable single-file HTML5 web game or web app (like Snake, Tic-Tac-Toe, calculator, utility) and generate both its live play URL and download link.",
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
                    name = TOOL_SELF_UPDATE_APP,
                    description = "Update JARVIS AI's own Kotlin source files with a real feature or function edit after owner permission, followed by mandatory file read-back verification. Never claim an update succeeded unless verified=true.",
                    properties = JSONObject().put(
                        "feature_request",
                        prop("STRING", "Clear description of the new feature or function the owner asked to add to the app.")
                    ),
                    required = listOf("feature_request")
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
