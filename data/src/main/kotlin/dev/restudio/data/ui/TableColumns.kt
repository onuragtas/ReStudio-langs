package dev.restudio.data.ui

import com.intellij.util.ui.JBUI
import javax.swing.JTable

/** Sets the column widths of a result table from the header and the first rows. */
object TableColumns {
  /** The rows that the width looks at. More rows cost time on a wide result. */
  private const val SAMPLE_ROWS = 50

  fun fit(table: JTable) {
    val min = JBUI.scale(48)
    val max = JBUI.scale(400)
    val padding = JBUI.scale(16)
    for (column in 0 until table.columnCount) {
      val tableColumn = table.columnModel.getColumn(column)
      val header = table.tableHeader.defaultRenderer
        .getTableCellRendererComponent(table, tableColumn.headerValue, false, false, -1, column).preferredSize.width
      var width = header
      for (row in 0 until minOf(table.rowCount, SAMPLE_ROWS)) {
        val cell = table.prepareRenderer(table.getCellRenderer(row, column), row, column)
        width = maxOf(width, cell.preferredSize.width)
      }
      tableColumn.preferredWidth = (width + padding).coerceIn(min, max)
    }
  }
}
