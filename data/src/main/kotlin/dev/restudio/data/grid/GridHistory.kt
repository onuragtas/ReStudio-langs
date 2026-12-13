package dev.restudio.data.grid

import dev.restudio.data.ui.ResultTableModel
import javax.swing.event.TableModelEvent
import javax.swing.event.TableModelListener

/**
 * Undo and redo of the unsaved changes of a result table: changed cells, new rows and rows marked for delete.
 *
 * After each change of the model, the history keeps a snapshot of the changes before it. New rows from the database
 * clear the history.
 */
class GridHistory(private val model: ResultTableModel) : TableModelListener {
  private val undo = ArrayDeque<ResultTableModel.Snapshot>()
  private val redo = ArrayDeque<ResultTableModel.Snapshot>()
  private var current = model.snapshot()
  private var restoring = false

  init {
    model.addTableModelListener(this)
  }

  val canUndo: Boolean get() = undo.isNotEmpty()
  val canRedo: Boolean get() = redo.isNotEmpty()

  override fun tableChanged(e: TableModelEvent) {
    if (restoring) return
    if (e.firstRow == TableModelEvent.HEADER_ROW) {
      undo.clear()
      redo.clear()
      current = model.snapshot()
      return
    }
    val next = model.snapshot()
    if (next == current) return
    undo.addLast(current)
    if (undo.size > MAX_STEPS) undo.removeFirst()
    redo.clear()
    current = next
  }

  /** Runs [block] as one step, for example a paste of many rows. */
  fun <T> batch(block: () -> T): T {
    val before = current
    restoring = true
    try {
      return block()
    }
    finally {
      restoring = false
      val next = model.snapshot()
      if (next != before) {
        undo.addLast(before)
        redo.clear()
        current = next
      }
    }
  }

  fun undo() = step(undo, redo)

  fun redo() = step(redo, undo)

  private fun step(from: ArrayDeque<ResultTableModel.Snapshot>, to: ArrayDeque<ResultTableModel.Snapshot>) {
    val snapshot = from.removeLastOrNull() ?: return
    to.addLast(current)
    current = snapshot
    restoring = true
    try {
      model.restore(snapshot)
    }
    finally {
      restoring = false
    }
  }

  private companion object {
    const val MAX_STEPS = 200
  }
}
