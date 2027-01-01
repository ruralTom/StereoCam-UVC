package com.example.meuapp3d

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat

/**
 * Rows for the Advanced Settings dialog.
 *
 * The list mixes three behaviours, so each row says what it does:
 *  - KIND_DIALOG  opens another dialog  -> trailing chevron, current value as summary
 *  - KIND_SWITCH  toggles a setting     -> Switch, no chevron
 *  - KIND_ACTION  runs immediately      -> plain row, no indicator
 *  - KIND_HEADER  section label         -> not selectable
 */
class SettingsListAdapter(
    private val context: Context,
    private val onAction: (Int) -> Unit
) : BaseAdapter() {

    companion object {
        const val KIND_HEADER = 0
        const val KIND_DIALOG = 1
        const val KIND_ACTION = 2
        const val KIND_SWITCH = 3

        private const val TAG_HEADER = "settings_header"
        private const val TAG_ROW = "settings_row"
    }

    data class Row(
        val kind: Int,
        val title: String,
        val summary: String? = null,
        val actionId: Int = -1,
        val checked: Boolean = false,
        val enabled: Boolean = true
    )

    private var rows: List<Row> = emptyList()

    fun submit(newRows: List<Row>) {
        rows = newRows
        notifyDataSetChanged()
    }

    override fun getCount(): Int = rows.size
    override fun getItem(position: Int): Any = rows[position]
    override fun getItemId(position: Int): Long = position.toLong()
    override fun areAllItemsEnabled(): Boolean = false
    override fun isEnabled(position: Int): Boolean =
        rows[position].kind != KIND_HEADER && rows[position].enabled

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = rows[position]
        if (row.kind == KIND_HEADER) return headerView(row, convertView, parent)
        return rowView(row, convertView, parent)
    }

    private fun headerView(row: Row, convertView: View?, parent: ViewGroup?): View {
        val view = if (convertView?.tag == TAG_HEADER) convertView else
            LayoutInflater.from(context).inflate(R.layout.item_setting_header, parent, false)
                .also { it.tag = TAG_HEADER }
        (view as TextView).text = row.title
        return view
    }

    private fun rowView(row: Row, convertView: View?, parent: ViewGroup?): View {
        val view = if (convertView?.tag == TAG_ROW) convertView else
            LayoutInflater.from(context).inflate(R.layout.item_setting_row, parent, false)
                .also { it.tag = TAG_ROW }

        val title = view.findViewById<TextView>(R.id.txtSettingTitle)
        val summary = view.findViewById<TextView>(R.id.txtSettingSummary)
        val toggle = view.findViewById<SwitchCompat>(R.id.switchSetting)
        val chevron = view.findViewById<TextView>(R.id.txtSettingChevron)

        title.text = row.title
        if (row.summary.isNullOrEmpty()) {
            summary.visibility = View.GONE
        } else {
            summary.text = row.summary
            summary.visibility = View.VISIBLE
        }

        // Detach before setting state so recycling never fires a stale callback
        toggle.setOnCheckedChangeListener(null)

        // A row that has nothing to act on right now is dimmed instead of removed,
        // so the setting stays where the user expects it.
        val dim = if (row.enabled) 1f else 0.38f
        title.alpha = dim
        summary.alpha = dim
        chevron.alpha = dim
        toggle.alpha = dim

        when (row.kind) {
            KIND_SWITCH -> {
                toggle.visibility = View.VISIBLE
                chevron.visibility = View.GONE
                toggle.isChecked = row.checked
                if (row.enabled) {
                    toggle.setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked != row.checked) onAction(row.actionId)
                    }
                    view.setOnClickListener { toggle.toggle() }
                } else {
                    view.setOnClickListener(null)
                }
            }
            KIND_DIALOG -> {
                toggle.visibility = View.GONE
                chevron.visibility = View.VISIBLE
                view.setOnClickListener { if (row.enabled) onAction(row.actionId) }
            }
            else -> {
                toggle.visibility = View.GONE
                chevron.visibility = View.GONE
                view.setOnClickListener { if (row.enabled) onAction(row.actionId) }
            }
        }
        return view
    }
}
