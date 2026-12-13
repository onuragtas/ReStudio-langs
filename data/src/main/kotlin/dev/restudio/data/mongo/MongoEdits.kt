package dev.restudio.data.mongo

import dev.restudio.data.api.EditTarget
import dev.restudio.data.api.RowEdit
import org.bson.BsonDocument

/** One write of a changed grid. [filter] finds the document of an update and of a delete. */
internal sealed interface MongoWrite {
  data class Update(val filter: BsonDocument, val set: BsonDocument) : MongoWrite
  data class Delete(val filter: BsonDocument) : MongoWrite
  data class Insert(val document: BsonDocument) : MongoWrite
}

/** Turns the changes of the grid into the writes of both drivers. */
internal object MongoEdits {
  /**
   * Reads all the cell texts before the first write, so a bad value writes nothing. [find] gives the document of a filter. It
   * gives the number types in a changed object or array.
   */
  fun writes(target: EditTarget, edits: List<RowEdit>, find: (BsonDocument) -> BsonDocument?): List<MongoWrite> = edits.map { edit ->
    when (edit) {
      is RowEdit.Update -> {
        val filter = filter(edit)
        val values = edit.changes.mapValues { (field, text) -> MongoTypes.value(edit.types[field], text) }
        val old = if (values.values.any { it.isDocument || it.isArray }) find(filter) else null
        val set = BsonDocument()
        values.forEach { (field, value) -> set[field] = MongoTypes.align(old?.get(field), value) }
        MongoWrite.Update(filter, set)
      }
      is RowEdit.Delete -> MongoWrite.Delete(filter(edit))
      is RowEdit.Insert -> MongoWrite.Insert(MongoJson.insertDocument(edit.values, target.types))
    }
  }

  private fun filter(edit: RowEdit): BsonDocument {
    val text = edit.key[MongoJson.ID]
    val type = edit.types[MongoJson.ID]
    return BsonDocument(MongoJson.ID, if (type != null) MongoTypes.value(type, text) else MongoJson.id(text))
  }
}
