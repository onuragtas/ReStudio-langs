package dev.restudio.data.mongo.legacy;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCredential;
import com.mongodb.ServerAddress;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonValue;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;

import javax.net.ssl.SSLContext;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The bridge between the plugin and the legacy MongoDB driver (3.12).
 * <p>
 * The plugin loads this class in a separate class loader, so it uses only JDK types in its methods. A document goes in
 * and out as Extended JSON text. A list of documents is the JSON document {@code {"d": [...]}}.
 */
@SuppressWarnings("unused")
public final class LegacyBridge implements AutoCloseable {
  private static final JsonWriterSettings JSON = JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build();

  private final MongoClient client;

  /**
   * Opens a client. A null {@code connectionString} uses {@code hosts} and {@code ports}. A null {@code user} sends no
   * credential. A null {@code sslContext} turns TLS off.
   */
  public LegacyBridge(String connectionString, String[] hosts, int[] ports, String user, String authDatabase, char[] password,
                      SSLContext sslContext, boolean invalidHostNameAllowed, int timeoutSeconds) {
    MongoClientSettings.Builder builder = MongoClientSettings.builder()
      .applyToClusterSettings(it -> it.serverSelectionTimeout(timeoutSeconds, TimeUnit.SECONDS))
      .applyToSocketSettings(it -> it.connectTimeout(timeoutSeconds, TimeUnit.SECONDS));
    if (connectionString != null) {
      builder.applyConnectionString(new ConnectionString(connectionString));
    }
    else {
      List<ServerAddress> addresses = new ArrayList<>();
      for (int i = 0; i < hosts.length; i++) {
        addresses.add(new ServerAddress(hosts[i], ports[i]));
      }
      builder.applyToClusterSettings(it -> it.hosts(addresses));
    }
    if (sslContext != null) {
      builder.applyToSslSettings(it -> it.enabled(true).invalidHostNameAllowed(invalidHostNameAllowed).context(sslContext));
    }
    if (user != null) {
      builder.credential(MongoCredential.createCredential(user, authDatabase, password));
    }
    client = MongoClients.create(builder.build());
  }

  /** Runs the command {@code json} on {@code database} and gives the reply. */
  public String command(String database, String json) {
    return client.getDatabase(database).runCommand(BsonDocument.parse(json), BsonDocument.class).toJson(JSON);
  }

  /** The first {@code limit} documents of a find. A null {@code projection} or {@code sort} is no value. */
  public String find(String database, String collection, String filter, String projection, String sort, int skip, int limit) {
    FindIterable<BsonDocument> find = collection(database, collection).find(BsonDocument.parse(filter)).skip(skip).limit(limit);
    if (projection != null) find.projection(BsonDocument.parse(projection));
    if (sort != null) find.sort(BsonDocument.parse(sort));
    return list(find.iterator(), limit);
  }

  /** The first {@code limit} documents of the pipeline {@code {"d": [...]}}. */
  public String aggregate(String database, String collection, String pipeline, int limit) {
    List<BsonDocument> stages = new ArrayList<>();
    for (BsonValue stage : BsonDocument.parse(pipeline).getArray("d")) {
      stages.add(stage.asDocument());
    }
    return list(collection(database, collection).aggregate(stages).batchSize(Math.min(limit, 1000)).iterator(), limit);
  }

  private MongoCollection<BsonDocument> collection(String database, String collection) {
    return client.getDatabase(database).getCollection(collection, BsonDocument.class);
  }

  private static String list(MongoCursor<BsonDocument> cursor, int limit) {
    BsonArray result = new BsonArray();
    try {
      while (result.size() < limit && cursor.hasNext()) {
        result.add(cursor.next());
      }
    }
    finally {
      cursor.close();
    }
    return new BsonDocument("d", result).toJson(JSON);
  }

  @Override
  public void close() {
    client.close();
  }
}
