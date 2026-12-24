package com.example.clipboardviewer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doOnTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.clipboardviewer.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 收藏夹管理主界面：
 *  - 登录后从 Worker 拉取当前账号的全部收藏夹；
 *  - 切换收藏夹、搜索条目（查）；
 *  - 新增 / 编辑 / 移动 / 删除条目，新建 / 重命名 / 删除收藏夹（增删改）。
 *
 * 所有修改操作都会先重新拉取云端最新数据，再整包提交 /save，
 * 避免用本地旧快照覆盖其它设备刚做的修改。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val adapter = FavAdapter(
        onClick = { row -> showEditItemDialog(row.item) },
        onLongClick = { row -> showItemActions(row.item) }
    )
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private lateinit var folderAdapter: ArrayAdapter<String>
    private lateinit var urlAdapter: ArrayAdapter<String>

    private var folders: MutableList<Folder> = mutableListOf()
    private var currentFolderName: String? = null
    private var busy = false
    private var ignoreSpinnerEvents = false

    // 登录时可选的只读 Worker 地址。
    private val presetUrls = listOf(
        "https://clipboard-fav-worker.mybrowser.workers.dev",
        "https://pyime.mybrowser.workers.dev"
    )
    private val defaultUrl = presetUrls[0]

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter

        urlAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, mutableListOf())
        urlAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.urlSpinner.adapter = urlAdapter
        urlAdapter.addAll(presetUrls)

        folderAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, mutableListOf())
        folderAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        binding.folderSpinner.adapter = folderAdapter
        binding.folderSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (ignoreSpinnerEvents) return
                val name = folders.getOrNull(position)?.name ?: return
                if (name != currentFolderName) {
                    currentFolderName = name
                    updateList()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.loginButton.setOnClickListener { doLogin() }
        binding.passInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                doLogin()
                true
            } else {
                false
            }
        }
        binding.refreshButton.setOnClickListener { loadData() }
        binding.logoutButton.setOnClickListener { confirmLogout() }
        binding.foldersButton.setOnClickListener { showFolderMenu() }
        binding.addItemButton.setOnClickListener { showEditItemDialog(null) }
        binding.searchInput.doOnTextChanged { _, _, _, _ -> updateList() }

        selectUrl(prefs.getString(KEY_URL, defaultUrl) ?: defaultUrl)
        binding.userInput.setText(prefs.getString(KEY_USER, "") ?: "")

        if (hasValidToken()) {
            showContent()
            loadData()
        } else {
            showLogin()
        }
    }

    // ---------- 登录态 ----------

    private fun currentUrl(): String = prefs.getString(KEY_URL, defaultUrl) ?: defaultUrl

    /** 选中 [url]；不在预设列表里时（如旧版本保存的自定义地址）临时加入以便兼容。 */
    private fun selectUrl(url: String) {
        val normalized = ClipboardApi.normalizeUrl(url)
        var idx = urlAdapter.getPosition(normalized)
        if (idx < 0) {
            urlAdapter.add(normalized)
            idx = urlAdapter.getPosition(normalized)
        }
        binding.urlSpinner.setSelection(idx)
    }

    private fun selectedUrl(): String =
        binding.urlSpinner.selectedItem as? String ?: defaultUrl

    private fun currentToken(): String = prefs.getString(KEY_TOKEN, "") ?: ""

    private fun hasValidToken(): Boolean {
        val token = currentToken()
        val exp = prefs.getLong(KEY_EXP, 0L)
        return token.isNotEmpty() && System.currentTimeMillis() / 1000 < exp - 60
    }

    private fun clearLoginState() {
        prefs.edit().remove(KEY_TOKEN).remove(KEY_EXP).apply()
    }

    private fun doLogin() {
        val rawUrl = selectedUrl().trim()
        val user = binding.userInput.text.toString().trim()
        val pass = binding.passInput.text.toString()
        if (rawUrl.isEmpty() || user.isEmpty() || pass.isEmpty()) {
            showLoginError("请选择 Worker 地址并填写账号和密码")
            return
        }
        val url = ClipboardApi.normalizeUrl(rawUrl)
        launchNetwork(onError = { msg -> showLoginError("登录失败：$msg") }) {
            val (token, exp) = withContext(Dispatchers.IO) {
                ClipboardApi.login(url, user, pass)
            }
            prefs.edit()
                .putString(KEY_URL, url)
                .putString(KEY_USER, user)
                .putString(KEY_TOKEN, token)
                .putLong(KEY_EXP, exp)
                .apply()
            binding.passInput.setText("")
            binding.loginError.visibility = View.GONE
            showContent()
            try {
                val loaded = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }
                folders = loaded.toMutableList()
                bindFolders(null)
            } catch (e: ApiException) {
                if (e.code == 401) {
                    clearLoginState()
                    showLogin()
                    showLoginError("登录已过期，请重新登录")
                } else {
                    showContentError("登录成功，但加载收藏夹失败：${e.message}")
                }
            } catch (e: Exception) {
                showContentError("登录成功，但加载收藏夹失败：${e.message ?: "未知错误"}")
            }
        }
    }

    private fun confirmLogout() {
        AlertDialog.Builder(this)
            .setTitle("登出")
            .setMessage("确定退出当前账号吗？")
            .setPositiveButton("登出") { _, _ -> logout() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun logout() {
        clearLoginState()
        folders = mutableListOf()
        currentFolderName = null
        adapter.submit(emptyList())
        binding.searchInput.setText("")
        binding.passInput.setText("")
        binding.userInput.setText(prefs.getString(KEY_USER, "") ?: "")
        selectUrl(prefs.getString(KEY_URL, defaultUrl) ?: defaultUrl)
        showLogin()
    }

    private fun onSessionExpired() {
        clearLoginState()
        folders = mutableListOf()
        currentFolderName = null
        adapter.submit(emptyList())
        showLogin()
        showLoginError("登录已过期，请重新登录")
    }

    // ---------- 界面切换 / 通用网络任务 ----------

    private fun showLogin() {
        binding.loginPanel.visibility = View.VISIBLE
        binding.contentPanel.visibility = View.GONE
        binding.progressBar.visibility = View.GONE
    }

    private fun showContent() {
        binding.loginPanel.visibility = View.GONE
        binding.contentPanel.visibility = View.VISIBLE
        binding.accountText.text = "账号：${prefs.getString(KEY_USER, "") ?: ""}"
        binding.errorText.visibility = View.GONE
    }

    private fun setBusy(value: Boolean) {
        busy = value
        binding.progressBar.visibility = if (value) View.VISIBLE else View.GONE
        binding.loginButton.isEnabled = !value
        binding.refreshButton.isEnabled = !value
        binding.logoutButton.isEnabled = !value
        binding.foldersButton.isEnabled = !value
        binding.addItemButton.isEnabled = !value
        binding.folderSpinner.isEnabled = !value
        binding.urlSpinner.isEnabled = !value
    }

    /**
     * 在生命周期协程里执行一次网络任务（block 在主线程调度器上运行，
     * 内部网络调用需自行 withContext(Dispatchers.IO)）。
     */
    private fun launchNetwork(onError: ((String) -> Unit)? = null, block: suspend () -> Unit) {
        if (busy) return
        setBusy(true)
        binding.errorText.visibility = View.GONE
        lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "操作失败"
                if (onError != null) {
                    onError(msg)
                } else if (e is ApiException && e.code == 401) {
                    onSessionExpired()
                } else {
                    showContentError(msg)
                    toast(msg)
                }
            } finally {
                setBusy(false)
            }
        }
    }

    private fun showLoginError(msg: String) {
        binding.loginError.text = msg
        binding.loginError.visibility = View.VISIBLE
    }

    private fun showContentError(msg: String) {
        binding.errorText.text = msg
        binding.errorText.visibility = View.VISIBLE
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ---------- 读取 / 列表展示 ----------

    private fun loadData() {
        if (!hasValidToken()) {
            onSessionExpired()
            return
        }
        launchNetwork {
            val url = currentUrl()
            val token = currentToken()
            val loaded = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }
            folders = loaded.toMutableList()
            bindFolders(currentFolderName)
            binding.errorText.visibility = View.GONE
        }
    }

    /** 更新收藏夹下拉框，尽量保持选中 [preferred]（不存在则选第一个）。 */
    private fun bindFolders(preferred: String?) {
        val names = folders.map { it.name }
        ignoreSpinnerEvents = true
        folderAdapter.clear()
        folderAdapter.addAll(folders.map { "${it.name}  (${it.items.size})" })
        folderAdapter.notifyDataSetChanged()
        val idx = if (preferred != null && preferred in names) names.indexOf(preferred) else 0
        currentFolderName = names.getOrNull(idx)
        if (idx >= 0) binding.folderSpinner.setSelection(idx)
        ignoreSpinnerEvents = false
        updateList()
    }

    private fun updateList() {
        val folder = folders.firstOrNull { it.name == currentFolderName }
        val query = binding.searchInput.text.toString().trim()
        val allItems = folder?.items.orEmpty()
        val visible = if (query.isEmpty()) {
            allItems
        } else {
            allItems.filter {
                it.text.contains(query, ignoreCase = true) ||
                    it.description.contains(query, ignoreCase = true)
            }
        }
        adapter.submit(visible.mapIndexed { index, item -> FavRow(index + 1, item) })

        binding.statusText.text = when {
            folder == null -> "还没有收藏夹"
            query.isEmpty() -> "${folder.name} · 共 ${allItems.size} 条"
            else -> "${folder.name} · 匹配 ${visible.size} / ${allItems.size} 条"
        }
        binding.emptyText.text = when {
            folder == null -> "还没有收藏夹，点击「管理收藏夹」新建一个"
            allItems.isEmpty() -> "这个收藏夹还是空的，点下方「新增条目」添加"
            visible.isEmpty() -> "没有匹配「$query」的条目"
            else -> ""
        }
        binding.emptyText.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
    }

    // ---------- 条目操作 ----------

    private fun showEditItemDialog(existing: FavItem?) {
        val folderName = currentFolderName
        if (folderName == null) {
            toast("请先新建或选择一个收藏夹")
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_edit_item, null)
        val textInput = view.findViewById<EditText>(R.id.textInput)
        val descInput = view.findViewById<EditText>(R.id.descInput)
        textInput.setText(existing?.text ?: "")
        descInput.setText(existing?.description ?: "")

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "新增条目 · $folderName" else "编辑条目")
            .setView(view)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = textInput.text.toString()
                val desc = descInput.text.toString()
                if (text.isBlank()) {
                    textInput.error = "内容不能为空"
                    return@setOnClickListener
                }
                if (busy) {
                    toast("正在处理，请稍候")
                    return@setOnClickListener
                }
                dialog.dismiss()
                if (existing == null) {
                    doAddItem(folderName, text, desc)
                } else {
                    doEditItem(folderName, existing, text, desc)
                }
            }
        }
        dialog.show()
    }

    private fun showItemActions(item: FavItem) {
        val folderName = currentFolderName ?: return
        val options = arrayOf("编辑", "复制内容", "移动到其他收藏夹", "删除")
        AlertDialog.Builder(this)
            .setTitle(preview(item.text, 40))
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showEditItemDialog(item)
                    1 -> copyToClipboard(item.text)
                    2 -> showMoveDialog(folderName, item)
                    3 -> confirmDeleteItem(folderName, item)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("收藏内容", text))
        toast("已复制到剪贴板")
    }

    private fun confirmDeleteItem(folderName: String, item: FavItem) {
        AlertDialog.Builder(this)
            .setTitle("删除条目")
            .setMessage(preview(item.text))
            .setPositiveButton("删除") { _, _ -> doDeleteItem(folderName, item) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doAddItem(folderName: String, text: String, desc: String) {
        launchNetwork {
            val url = currentUrl()
            val token = currentToken()
            withContext(Dispatchers.IO) {
                val latest = ClipboardApi.loadAll(url, token)
                val idx = latest.indexOfFirst { it.name == folderName }
                if (idx < 0) throw ApiException("收藏夹「$folderName」已不存在，请刷新后重试")
                val target = latest[idx]
                val changed = latest.toMutableList()
                changed[idx] = target.copy(items = target.items + FavItem(0, text, desc))
                ClipboardApi.saveAll(url, token, changed)
            }
            folders = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }.toMutableList()
            bindFolders(folderName)
            toast("已新增")
        }
    }

    private fun doEditItem(folderName: String, existing: FavItem, text: String, desc: String) {
        if (existing.id <= 0) {
            toast("条目缺少 id，请刷新后重试")
            return
        }
        launchNetwork {
            val url = currentUrl()
            val token = currentToken()
            withContext(Dispatchers.IO) {
                val latest = ClipboardApi.loadAll(url, token)
                var found = false
                val changed = latest.map { folder ->
                    if (folder.name != folderName) {
                        folder
                    } else {
                        folder.copy(
                            items = folder.items.map { item ->
                                if (item.id == existing.id) {
                                    found = true
                                    item.copy(text = text, description = desc)
                                } else {
                                    item
                                }
                            }
                        )
                    }
                }
                if (!found) throw ApiException("条目已被其他设备修改或删除，请刷新后重试")
                ClipboardApi.saveAll(url, token, changed)
            }
            folders = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }.toMutableList()
            bindFolders(folderName)
            toast("已保存")
        }
    }

    private fun doDeleteItem(folderName: String, item: FavItem) {
        if (item.id <= 0) {
            toast("条目缺少 id，请刷新后重试")
            return
        }
        launchNetwork {
            val url = currentUrl()
            val token = currentToken()
            withContext(Dispatchers.IO) { ClipboardApi.deleteItem(url, token, item.id) }
            folders = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }.toMutableList()
            bindFolders(folderName)
            toast("已删除")
        }
    }

    private fun showMoveDialog(folderName: String, item: FavItem) {
        val targets = folders.map { it.name }.filter { it != folderName }
        if (targets.isEmpty()) {
            toast("没有其他收藏夹可移动")
            return
        }
        val names = targets.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("移动到…")
            .setItems(names) { _, which -> doMoveItem(folderName, names[which], item) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doMoveItem(fromFolder: String, toFolder: String, item: FavItem) {
        if (item.id <= 0) {
            toast("条目缺少 id，请刷新后重试")
            return
        }
        launchNetwork {
            val url = currentUrl()
            val token = currentToken()
            withContext(Dispatchers.IO) {
                val latest = ClipboardApi.loadAll(url, token)
                val from = latest.firstOrNull { it.name == fromFolder }
                    ?: throw ApiException("原收藏夹已不存在，请刷新后重试")
                if (latest.none { it.name == toFolder }) {
                    throw ApiException("目标收藏夹已不存在，请刷新后重试")
                }
                val moved = from.items.firstOrNull { it.id == item.id }
                    ?: throw ApiException("条目已被其他设备修改或删除，请刷新后重试")
                val changed = latest.map { folder ->
                    when (folder.name) {
                        fromFolder -> folder.copy(items = folder.items.filter { it.id != moved.id })
                        toFolder -> folder.copy(
                            items = folder.items + FavItem(0, moved.text, moved.description)
                        )
                        else -> folder
                    }
                }
                ClipboardApi.saveAll(url, token, changed)
            }
            folders = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }.toMutableList()
            bindFolders(fromFolder)
            toast("已移动到「$toFolder」")
        }
    }

    // ---------- 收藏夹操作 ----------

    private fun showFolderMenu() {
        val current = folders.firstOrNull { it.name == currentFolderName }
        val options = arrayOf("新建收藏夹", "重命名当前收藏夹", "删除当前收藏夹")
        AlertDialog.Builder(this)
            .setTitle("管理收藏夹")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showFolderNameDialog(null)
                    1 -> if (current == null) toast("请先选择收藏夹") else showFolderNameDialog(current.name)
                    2 -> if (current == null) toast("请先选择收藏夹") else confirmDeleteFolder(current.name, current.items.size)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showFolderNameDialog(oldName: String?) {
        val view = layoutInflater.inflate(R.layout.dialog_folder_name, null)
        val input = view.findViewById<EditText>(R.id.folderNameInput)
        if (oldName != null) {
            input.setText(oldName)
            input.setSelection(oldName.length)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (oldName == null) "新建收藏夹" else "重命名收藏夹")
            .setView(view)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    input.error = "名称不能为空"
                    return@setOnClickListener
                }
                if (busy) {
                    toast("正在处理，请稍候")
                    return@setOnClickListener
                }
                dialog.dismiss()
                if (oldName == null) doCreateFolder(name) else doRenameFolder(oldName, name)
            }
        }
        dialog.show()
    }

    private fun doCreateFolder(name: String) {
        launchNetwork {
            val url = currentUrl()
            val token = currentToken()
            withContext(Dispatchers.IO) {
                val latest = ClipboardApi.loadAll(url, token)
                if (latest.any { it.name == name }) {
                    throw ApiException("收藏夹「$name」已存在")
                }
                ClipboardApi.saveAll(url, token, latest + Folder(name, emptyList()))
            }
            folders = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }.toMutableList()
            bindFolders(name)
            toast("已创建收藏夹「$name」")
        }
    }

    private fun doRenameFolder(oldName: String, newName: String) {
        if (oldName == newName) return
        launchNetwork {
            val url = currentUrl()
            val token = currentToken()
            withContext(Dispatchers.IO) {
                val latest = ClipboardApi.loadAll(url, token)
                if (latest.none { it.name == oldName }) {
                    throw ApiException("收藏夹已不存在，请刷新后重试")
                }
                if (latest.any { it.name == newName }) {
                    throw ApiException("收藏夹「$newName」已存在")
                }
                val changed = latest.map { if (it.name == oldName) it.copy(name = newName) else it }
                ClipboardApi.saveAll(url, token, changed)
            }
            folders = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }.toMutableList()
            bindFolders(newName)
            toast("已重命名")
        }
    }

    private fun confirmDeleteFolder(name: String, count: Int) {
        AlertDialog.Builder(this)
            .setTitle("删除收藏夹")
            .setMessage("确定删除收藏夹「$name」及其中的 $count 条内容吗？此操作不可撤销。")
            .setPositiveButton("删除") { _, _ -> doDeleteFolder(name) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doDeleteFolder(name: String) {
        launchNetwork {
            val url = currentUrl()
            val token = currentToken()
            withContext(Dispatchers.IO) {
                val latest = ClipboardApi.loadAll(url, token)
                if (latest.none { it.name == name }) {
                    throw ApiException("收藏夹已不存在，请刷新后重试")
                }
                ClipboardApi.saveAll(url, token, latest.filter { it.name != name })
            }
            folders = withContext(Dispatchers.IO) { ClipboardApi.loadAll(url, token) }.toMutableList()
            bindFolders(null)
            toast("已删除收藏夹")
        }
    }

    // ---------- 辅助 ----------

    private fun preview(text: String, max: Int = 80): String {
        val oneLine = text.replace('\n', ' ').replace('\r', ' ').trim()
        if (oneLine.isEmpty()) return "(空内容)"
        return if (oneLine.length <= max) oneLine else oneLine.substring(0, max) + "…"
    }

    companion object {
        private const val PREFS = "clipboard_favorites"
        private const val KEY_URL = "worker_url"
        private const val KEY_USER = "username"
        private const val KEY_TOKEN = "token"
        private const val KEY_EXP = "expires_at"
    }
}
