package com.sahil.chibi.plugins

import android.content.Context
import com.sahil.chibi.ParamSpec
import org.json.JSONObject

/** One input on a Settings card. secret = hide the text. toggle = an on/off switch instead of a text box. */
class PluginField(val key: String, val label: String, val hint: String = "", val secret: Boolean = false, val toggle: Boolean = false)

/**
 * One tool a plugin gives Nana.
 * readOnly: only reads data. ask: for tools that send or change something, returns the text of the Allow card,
 * or null when this particular call needs no card. usage: the example arguments shown to the AI (optional).
 */
class PluginTool(
    val name: String,
    val desc: String,
    val params: List<ParamSpec>,
    val readOnly: Boolean,
    val ask: ((JSONObject) -> String?)? = null,
    val usage: String? = null,
    val run: (Context, JSONObject) -> String
)

/**
 * Every connected app implements this. To add a new app: write one file with an object that implements Plugin,
 * then add that object to the list in PluginManager.all. Nothing else in the app changes.
 */
interface Plugin {
    /** Short stable id, lowercase (telegram, composio). */
    val id: String
    val name: String
    /** One emoji or letter shown on the card. */
    val icon: String
    val description: String
    /** Inputs the card shows before Connect. */
    val fields: List<PluginField>
    /** Hint shown under the card. */
    val help: String
    val tools: List<PluginTool>

    /** Extra settings shown after the app is connected (switches, ids). */
    val options: List<PluginField> get() = emptyList()
    fun optionValues(ctx: Context): Map<String, String> = emptyMap()
    fun saveOptions(ctx: Context, input: Map<String, String>) {}

    fun isConnected(ctx: Context): Boolean
    /** Account or bot name shown next to Connected, or "". */
    fun account(ctx: Context): String

    /**
     * Starts the connection. input holds the values of fields. done(ok, message) is called once, on any thread.
     */
    fun connect(ctx: Context, input: Map<String, String>, done: (Boolean, String) -> Unit)
    fun disconnect(ctx: Context)
}
