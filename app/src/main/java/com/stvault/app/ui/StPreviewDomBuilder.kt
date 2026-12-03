package com.stvault.app.ui

import android.content.Context
import android.webkit.WebResourceResponse
import com.stvault.app.core.ImageDownloader
import java.io.ByteArrayInputStream
import java.io.File

data class StPreviewProfile(
    val aiNameRaw: String,
    val userNameRaw: String,
    val aiNameHtml: String,
    val userNameHtml: String,
    val aiTextHtml: String,
    val userTextHtml: String,
    val botAvatarUrl: String,
    val userAvatarUrl: String
)

/**
 * Shared 1:1 official SillyTavern DOM & preview profile builder used by both
 * [ThemePreviewActivity] and [ComponentPreviewActivity] (helper script preview).
 * Structure strictly matches official SillyTavern release `public/index.html`
 * and `#message_template` so native CSS (`style.css`, `mobile-styles.css`,
 * `quick-reply.css`) and user themes apply without hand-written override hacks.
 */
object StPreviewDomBuilder {

    const val DEFAULT_AI_NAME = "Seraphina"
    const val DEFAULT_USER_NAME = "You"
    const val DEFAULT_AI_TEXT = "欢迎回到酒馆。这是一段基于真实酒馆前端样式渲染的主题预览。"
    const val DEFAULT_USER_TEXT = "这套美化的顶栏、气泡边框、字体和底栏看起来如何？"

    val DOC_HEIGHT_SCRIPT: String = """
<script>
(function(){
  var documentHeight = function(){
    document.documentElement.style.setProperty('--doc-height', window.innerHeight + 'px');
  };
  window.addEventListener('resize', documentHeight);
  documentHeight();
})();
</script>
    """.trimIndent()

    fun escHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    fun formatPreviewRichText(raw: String): String {
        val escaped = escHtml(raw).replace("\r\n", "\n")
        val hasExplicitQuote = Regex("""[“”「」『』]|&quot;""").containsMatchIn(escaped)
        val lines = escaped.split("\n")
        val out = mutableListOf<String>()
        val bqBuf = mutableListOf<String>()
        fun flushBq() {
            if (bqBuf.isEmpty()) return
            out.add("<blockquote><p>${bqBuf.joinToString("<br>")}</p></blockquote>")
            bqBuf.clear()
        }
        fun fmtLine(l: String): String {
            var s = l
                .replace(Regex("`([^`]+)`"), "<code>$1</code>")
                .replace(Regex("\\*\\*([^*]+)\\*\\*"), "<strong>$1</strong>")
                .replace(Regex("__([^_]+)__"), "<u>$1</u>")
                .replace(Regex("(^|[^*])\\*([^*]+)\\*(?!\\*)"), "$1<em>$2</em>")
            s = if (hasExplicitQuote) {
                s.replace(Regex("""(“[^“”]+”|「[^「」]+」|『[^『』]+』|&quot;.+?&quot;)"""), "<q>$1</q>")
            } else {
                "<q>“$s”</q>"
            }
            return s
        }
        for (line in lines) {
            if (line.trimStart().startsWith("&gt;")) {
                bqBuf.add(fmtLine(line.trimStart().removePrefix("&gt;").trimStart()))
            } else {
                flushBq()
                out.add(fmtLine(line))
            }
        }
        flushBq()
        return out.joinToString("<br>")
            .replace("</blockquote><br>", "</blockquote>")
            .replace("<br><blockquote>", "<blockquote>")
    }

    fun loadPreviewProfile(context: Context, stamp: Long = System.currentTimeMillis()): StPreviewProfile {
        val prefs = context.getSharedPreferences("st_preview_prefs", Context.MODE_PRIVATE)
        val aiAvatarFile = File(context.filesDir, "preview_ai_avatar.img")
        val userAvatarFile = File(context.filesDir, "preview_user_avatar.img")

        val botAvatar = if (aiAvatarFile.exists()) {
            "__preview__/ai_avatar?t=$stamp"
        } else {
            "data:image/svg+xml;utf8," +
                "%3Csvg xmlns='http://www.w3.org/2000/svg' width='300' height='300' viewBox='0 0 100 100' preserveAspectRatio='xMidYMid slice'%3E" +
                "%3Cdefs%3E%3ClinearGradient id='g1' x1='0' y1='0' x2='1' y2='1'%3E" +
                "%3Cstop offset='0%25' stop-color='%237c6cf6'/%3E%3Cstop offset='100%25' stop-color='%2334d399'/%3E" +
                "%3C/linearGradient%3E%3C/defs%3E%3Crect width='100' height='100' fill='url(%23g1)'/%3E" +
                "%3Ctext x='50' y='63' font-size='44' font-family='sans-serif' font-weight='bold' fill='white' text-anchor='middle'%3EA%3C/text%3E%3C/svg%3E"
        }

        val userAvatar = if (userAvatarFile.exists()) {
            "__preview__/user_avatar?t=$stamp"
        } else {
            "data:image/svg+xml;utf8," +
                "%3Csvg xmlns='http://www.w3.org/2000/svg' width='300' height='300' viewBox='0 0 100 100' preserveAspectRatio='xMidYMid slice'%3E" +
                "%3Cdefs%3E%3ClinearGradient id='g2' x1='0' y1='0' x2='1' y2='1'%3E" +
                "%3Cstop offset='0%25' stop-color='%23f59e0b'/%3E%3Cstop offset='100%25' stop-color='%23f43f5e'/%3E" +
                "%3C/linearGradient%3E%3C/defs%3E%3Crect width='100' height='100' fill='url(%23g2)'/%3E" +
                "%3Ctext x='50' y='63' font-size='44' font-family='sans-serif' font-weight='bold' fill='white' text-anchor='middle'%3EU%3C/text%3E%3C/svg%3E"
        }

        val aiNameRaw = prefs.getString("ai_name", DEFAULT_AI_NAME) ?: DEFAULT_AI_NAME
        val userNameRaw = prefs.getString("user_name", DEFAULT_USER_NAME) ?: DEFAULT_USER_NAME
        val aiTextRaw = prefs.getString("ai_text", DEFAULT_AI_TEXT) ?: DEFAULT_AI_TEXT
        val userTextRaw = prefs.getString("user_text", DEFAULT_USER_TEXT) ?: DEFAULT_USER_TEXT

        return StPreviewProfile(
            aiNameRaw = aiNameRaw,
            userNameRaw = userNameRaw,
            aiNameHtml = escHtml(aiNameRaw),
            userNameHtml = escHtml(userNameRaw),
            aiTextHtml = formatPreviewRichText(aiTextRaw),
            userTextHtml = formatPreviewRichText(userTextRaw),
            botAvatarUrl = botAvatar,
            userAvatarUrl = userAvatar
        )
    }

    fun servePreviewAvatar(context: Context, localOrigin: String, url: String): WebResourceResponse? {
        val file = when {
            url.startsWith("${localOrigin}__preview__/ai_avatar") -> File(context.filesDir, "preview_ai_avatar.img")
            url.startsWith("${localOrigin}__preview__/user_avatar") -> File(context.filesDir, "preview_user_avatar.img")
            else -> return null
        }
        if (!file.exists()) {
            return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        return try {
            val bytes = file.readBytes()
            val mime = ImageDownloader.detectImageMime(bytes) ?: "image/png"
            WebResourceResponse(mime, null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), ByteArrayInputStream(bytes))
        } catch (_: Exception) {
            WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
    }

    private fun buildMesButtonsHtml(): String = """
            <div class="mes_buttons">
              <div title="Message Actions" class="mes_button extraMesButtonsHint fa-solid fa-ellipsis" data-i18n="[title]Message Actions"></div>
              <div class="extraMesButtons">
                <div title="Translate message" class="mes_button mes_translate fa-solid fa-language" data-i18n="[title]Translate message"></div>
                <div title="Exclude message from prompts" class="mes_button mes_hide fa-solid fa-eye" data-i18n="[title]Exclude message from prompts"></div>
                <div title="Create checkpoint" class="mes_button mes_create_bookmark fa-regular fa-solid fa-flag-checkered" data-i18n="[title]Create checkpoint"></div>
                <div title="Create branch" class="mes_button mes_create_branch fa-regular fa-code-branch" data-i18n="[title]Create Branch"></div>
                <div title="Copy" class="mes_button mes_copy fa-solid fa-copy" data-i18n="[title]Copy"></div>
              </div>
              <div class="mes_button mes_bookmark fa-solid fa-flag"></div>
              <div title="Edit" class="mes_button mes_edit fa-solid fa-pencil" data-i18n="[title]Edit"></div>
            </div>
            <div class="mes_edit_buttons">
              <div class="mes_edit_done menu_button fa-solid fa-check" title="Confirm"></div>
              <div class="mes_edit_copy menu_button fa-solid fa-copy" title="Copy this message"></div>
              <div class="mes_edit_add_reasoning menu_button fa-solid fa-lightbulb" title="Add a reasoning block"></div>
              <div class="mes_edit_cancel menu_button fa-solid fa-xmark" title="Cancel"></div>
            </div>
    """.trimIndent()

    private fun buildReasoningBlockHtml(contentHtml: String): String = """
          <details class="mes_reasoning_details">
            <summary class="mes_reasoning_summary flex-container">
              <div class="mes_reasoning_header_block flex-container">
                <div class="mes_reasoning_header flex-container">
                  <span class="mes_reasoning_header_title" data-i18n="Thought for some time">思考了 3 秒</span>
                  <div class="mes_reasoning_arrow fa-solid fa-chevron-up"></div>
                </div>
              </div>
              <div class="mes_reasoning_actions flex-container">
                <div class="mes_reasoning_edit_done menu_button edit_button fa-solid fa-check" title="Confirm"></div>
                <div class="mes_reasoning_delete menu_button edit_button fa-solid fa-trash-can" title="Remove reasoning"></div>
                <div class="mes_reasoning_edit_cancel menu_button edit_button fa-solid fa-xmark" title="Cancel edit"></div>
                <div class="mes_reasoning_close_all mes_button fa-solid fa-minimize" title="Collapse all reasoning blocks"></div>
                <div class="mes_reasoning_copy mes_button fa-solid fa-copy" title="Copy reasoning"></div>
                <div class="mes_reasoning_edit mes_button fa-solid fa-pencil" title="Edit reasoning"></div>
              </div>
            </summary>
            <div class="mes_reasoning">$contentHtml</div>
          </details>
    """.trimIndent()

    fun buildBodyHtml(
        profile: StPreviewProfile,
        extraAfterChatHtml: String = ""
    ): String {
        val aiName = profile.aiNameHtml
        val userName = profile.userNameHtml
        val botAvatar = profile.botAvatarUrl
        val userAvatar = profile.userAvatarUrl
        val aiText = profile.aiTextHtml
        val userText = profile.userTextHtml
        val mesButtons = buildMesButtonsHtml()
        val reasoningBlock = buildReasoningBlockHtml(
            "<p>观察窗外的雨势与室内炉火，梳理角色的语气与回应节奏，准备以温和而自然的口吻展开对话。</p>"
        )
        val emptyReasoningBlock = buildReasoningBlockHtml("")

        return """
  <div id="preloader" style="display: none;"></div>
  <div id="bg1"></div>
  <div id="bg_custom"></div>

  <div id="top-bar"></div>
  <div id="top-settings-holder">
    <div id="ai-config-button" class="drawer">
      <div class="drawer-toggle drawer-header">
        <div id="leftNavDrawerIcon" class="drawer-icon fa-solid fa-sliders fa-fw closedIcon" title="AI Response Configuration" data-i18n="[title]AI Response Configuration"></div>
      </div>
      <div id="left-nav-panel" class="drawer-content fillLeft closedDrawer"></div>
    </div>
    <div id="sys-settings-button" class="drawer">
      <div class="drawer-toggle drawer-header">
        <div id="API-status-top" class="drawer-icon fa-solid fa-plug fa-fw closedIcon" title="API Connections" data-i18n="[title]API Connections;[no_connection_text]api_no_connection"></div>
      </div>
      <div id="rm_api_block" class="drawer-content closedDrawer"></div>
    </div>
    <div id="advanced-formatting-button" class="drawer">
      <div class="drawer-toggle">
        <div class="drawer-icon fa-solid fa-font fa-fw closedIcon" title="AI Response Formatting" data-i18n="[title]AI Response Formatting"></div>
      </div>
      <div id="AdvancedFormatting" class="drawer-content closedDrawer"></div>
    </div>
    <div id="WI-SP-button" class="drawer">
      <div class="drawer-toggle drawer-header">
        <div id="WIDrawerIcon" class="drawer-icon fa-solid fa-book-atlas fa-fw closedIcon" title="World Info" data-i18n="[title]World Info"></div>
      </div>
      <div id="WorldInfo" class="drawer-content closedDrawer"></div>
    </div>
    <div id="user-settings-button" class="drawer">
      <div class="drawer-toggle">
        <div class="drawer-icon fa-solid fa-user-cog fa-fw closedIcon" title="User Settings" data-i18n="[title]User Settings"></div>
      </div>
      <div id="user-settings-block" class="drawer-content closedDrawer"></div>
    </div>
    <div id="backgrounds-button" class="drawer">
      <div id="backgrounds-drawer-toggle" class="drawer-toggle drawer-header" title="Change Background Image" data-i18n="[title]Change Background Image">
        <div class="drawer-icon fa-solid fa-panorama fa-fw closedIcon"></div>
      </div>
      <div id="Backgrounds" class="drawer-content closedDrawer bg-drawer-layout"></div>
    </div>
    <div id="extensions-settings-button" class="drawer">
      <div class="drawer-toggle">
        <div class="drawer-icon fa-solid fa-cubes fa-fw closedIcon" title="Extensions" data-i18n="[title]Extensions"></div>
      </div>
      <div id="rm_extensions_block" class="drawer-content closedDrawer"></div>
    </div>
    <div id="persona-management-button" class="drawer">
      <div class="drawer-toggle">
        <div class="drawer-icon fa-solid fa-face-smile fa-fw closedIcon" title="Persona Management" data-i18n="[title]Persona Management"></div>
      </div>
      <div id="PersonaManagement" class="drawer-content closedDrawer"></div>
    </div>
    <div id="rightNavHolder" class="drawer">
      <div id="unimportantYes" class="drawer-toggle drawer-header">
        <div id="rightNavDrawerIcon" class="drawer-icon fa-solid fa-address-card fa-fw closedIcon" title="Character Management" data-i18n="[title]Character Management"></div>
      </div>
      <nav id="right-nav-panel" class="drawer-content closedDrawer fillRight"></nav>
    </div>
  </div>

  <div id="sheld">
    <div id="sheldheader" class="fa-solid fa-grip drag-grabber"></div>
    <div id="chat">
      <div class="mes reasoning" mesid="0" ch_name="$aiName" is_user="false" is_system="false" bookmark_link="" data-reasoning-state="done">
        <div class="for_checkbox"></div><input type="checkbox" class="del_checkbox">
        <div class="mesAvatarWrapper">
          <div class="avatar"><img src="$botAvatar" alt="AI"></div>
          <div class="mesIDDisplay">#0</div>
          <div class="mes_timer">1.4s</div>
          <div class="tokenCounterDisplay">52t</div>
        </div>
        <div class="swipe_left fa-solid fa-chevron-left"></div>
        <div class="mes_block">
          <div class="ch_name flex-container justifySpaceBetween">
            <div class="flex-container flex1 alignitemscenter">
              <div class="flex-container alignItemsBaseline">
                <span class="name_text">$aiName</span>
                <i class="mes_ghost fa-solid fa-ghost" title="This message is invisible for the AI"></i>
                <small class="timestamp">15:30</small>
              </div>
            </div>
            $mesButtons
          </div>
          $reasoningBlock
          <div class="mes_text">
            <p><em>窗外的雨声渐渐小了下来，壁炉里的木柴发出轻微的噼啪声。</em></p>
            <p>$aiText</p>
            <blockquote><p>引用块样式预览 · <code>code</code> 标签样式</p></blockquote>
          </div>
          <div class="mes_media_wrapper"></div>
          <div class="mes_file_wrapper"></div>
          <div class="mes_bias"></div>
        </div>
        <div class="flex-container swipeRightBlock flexFlowColumn flexNoGap">
          <div class="swipe_right fa-solid fa-chevron-right"></div>
          <div class="swipes-counter"></div>
        </div>
      </div>

      <div class="mes" mesid="1" ch_name="$userName" is_user="true" is_system="false" bookmark_link="">
        <div class="for_checkbox"></div><input type="checkbox" class="del_checkbox">
        <div class="mesAvatarWrapper">
          <div class="avatar"><img src="$userAvatar" alt="User"></div>
          <div class="mesIDDisplay">#1</div>
          <div class="tokenCounterDisplay">24t</div>
        </div>
        <div class="swipe_left fa-solid fa-chevron-left"></div>
        <div class="mes_block">
          <div class="ch_name flex-container justifySpaceBetween">
            <div class="flex-container flex1 alignitemscenter">
              <div class="flex-container alignItemsBaseline">
                <span class="name_text">$userName</span>
                <i class="mes_ghost fa-solid fa-ghost" title="This message is invisible for the AI"></i>
                <small class="timestamp">15:31</small>
              </div>
            </div>
            $mesButtons
          </div>
          $emptyReasoningBlock
          <div class="mes_text">
            <p>$userText</p>
            <p><em>合上手中的笔记本，抬头打量着四周的装潢。</em></p>
          </div>
          <div class="mes_media_wrapper"></div>
          <div class="mes_file_wrapper"></div>
          <div class="mes_bias"></div>
        </div>
        <div class="flex-container swipeRightBlock flexFlowColumn flexNoGap">
          <div class="swipe_right fa-solid fa-chevron-right"></div>
          <div class="swipes-counter"></div>
        </div>
      </div>

      <div class="mes last_mes swipes_visible last_swipe" mesid="2" ch_name="$aiName" is_user="false" is_system="false" bookmark_link="">
        <div class="for_checkbox"></div><input type="checkbox" class="del_checkbox">
        <div class="mesAvatarWrapper">
          <div class="avatar"><img src="$botAvatar" alt="AI"></div>
          <div class="mesIDDisplay">#2</div>
          <div class="mes_timer">0.9s</div>
          <div class="tokenCounterDisplay">36t</div>
        </div>
        <div class="swipe_left fa-solid fa-chevron-left"></div>
        <div class="mes_block">
          <div class="ch_name flex-container justifySpaceBetween">
            <div class="flex-container flex1 alignitemscenter">
              <div class="flex-container alignItemsBaseline">
                <span class="name_text">$aiName</span>
                <i class="mes_ghost fa-solid fa-ghost" title="This message is invisible for the AI"></i>
                <small class="timestamp">15:32</small>
              </div>
            </div>
            $mesButtons
          </div>
          $emptyReasoningBlock
          <div class="mes_text">
            <p><strong>加粗文本</strong>、<u>下划线</u> 与 <em>斜体动作</em>。<q>“右上角「设置」可自定义头像与对话文本。”</q></p>
          </div>
          <div class="mes_media_wrapper"></div>
          <div class="mes_file_wrapper"></div>
          <div class="mes_bias"></div>
        </div>
        <div class="flex-container swipeRightBlock flexFlowColumn flexNoGap">
          <div class="swipe_right fa-solid fa-chevron-right"></div>
          <div class="swipes-counter swipe-picker-enabled">2/3</div>
        </div>
      </div>
      $extraAfterChatHtml
    </div>

    <div id="form_sheld">
      <div id="dialogue_del_mes">
        <div id="dialogue_del_mes_ok" data-i18n="Delete" class="menu_button">Delete</div>
        <div id="dialogue_del_mes_cancel" data-i18n="Cancel" class="menu_button">Cancel</div>
      </div>
      <div id="send_form">
        <div id="qr--bar" class="flex-container">
          <div class="qr--buttons">
            <div class="qr--button menu_button">继续</div>
            <div class="qr--button menu_button">状态栏</div>
            <div class="qr--button menu_button">总结</div>
            <div class="qr--button menu_button">重生成</div>
          </div>
        </div>
        <div id="nonQRFormItems">
          <div id="leftSendForm" class="alignContentCenter">
            <div id="options_button" class="fa-solid fa-bars interactable"></div>
            <div id="extensionsMenuButton" class="fa-solid fa-magic-wand-sparkles interactable"></div>
          </div>
          <textarea id="send_textarea" name="text" class="mdHotkeys" placeholder="输入消息..." autocomplete="off"></textarea>
          <div id="rightSendForm" class="alignContentCenter">
            <div id="stscript_continue" title="Continue script execution" class="stscript_btn stscript_continue"><i class="fa-solid fa-play"></i></div>
            <div id="stscript_pause" title="Pause script execution" class="stscript_btn stscript_pause"><i class="fa-solid fa-pause"></i></div>
            <div id="stscript_stop" title="Abort script execution" class="stscript_btn stscript_stop"><i class="fa-solid fa-stop"></i></div>
            <div id="mes_stop" title="Abort request" class="mes_stop"><i class="fa-solid fa-circle-stop"></i></div>
            <div id="mes_impersonate" class="fa-solid fa-user-secret interactable displayNone" title="Ask AI to write your message for you"></div>
            <div id="mes_continue" class="fa-fw fa-solid fa-arrow-right interactable displayNone" title="Continue the last message"></div>
            <div id="send_but" class="fa-solid fa-paper-plane interactable" title="Send a message"></div>
          </div>
        </div>
      </div>
    </div>
  </div>
        """.trimIndent()
    }
}
