package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.discover.ConnectionScanner
import dev.restudio.data.discover.FoundConnection
import dev.restudio.data.discover.ScanContext
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.TlsMode

/** The connections that the scan finds in settings files and in code, and the texts that it must not take. */
class ConnectionScannerTest : BasePlatformTestCase() {
  private fun FoundConnection.text(): String = with(config) {
    val place = if (kind.usesFile) file else if (usesUrl) url else if (',' in host || "://" in host) "$host/$database" else "$host:$port/$database"
    "$kind $user:${password ?: "-"} $place" + (if (tlsMode == TlsMode.DISABLE) "" else " $tlsMode") + (if (note.name == "NONE") "" else " $note")
  }

  private fun check(file: String, text: String, vararg expected: String, context: ScanContext = ScanContext()) {
    val found = ConnectionScanner.scan(file, text.trimIndent(), context)
    assertEquals("$file: $text", expected.toList(), found.map { it.text() })
    for (one in found) assertFalse(one.toString() + one.key, one.password != null && one.password.length > 5 && one.password in one.toString() + one.key + one.config.url)
  }

  private fun none(file: String, text: String) = check(file, text)

  fun `test env files`() {
    check(".env", """
      # DATABASE_URL=postgres://old:old@old:5432/old
      export DATABASE_URL="postgresql://app:s%40cret@localhost:55432/shop?schema=public"
      REDIS_URL=redis://:hunter22@cache.internal:6380/2
    """, "PostgreSQL app:s@cret localhost:55432/shop", "Redis :hunter22 cache.internal:6380/2")
    check(".env", """
      APP_NAME=Laravel
      DB_CONNECTION=mysql
      DB_HOST=127.0.0.1
      DB_PORT=3306
      DB_DATABASE=shop
      DB_USERNAME=root
      DB_PASSWORD=
      REDIS_HOST=127.0.0.1
      REDIS_PASSWORD=null_pw
      REDIS_PORT=6379
      MAIL_HOST=mailpit
      MAIL_PORT=1025
      MAIL_USERNAME=mail
    """, "MySQL / MariaDB root:- 127.0.0.1:3306/shop", "Redis :null_pw 127.0.0.1:6379/")
    check(".env", "PG_HOST=db1.local\nPG_USER=u\nPG_PASSWORD='p#w d' # note\nPG_DB=x\nKAFKA_BROKERS=k1.lan:9092,k2.lan:9092\nES_URL=http://es.lan:9200",
          "PostgreSQL u:p#w d db1.local:5432/x", "Kafka :- k1.lan:9092,k2.lan:9092/", "Elasticsearch / OpenSearch :- es.lan:9200/")
    check(".env", "USER_NAME=app\nDATABASE_URL=mysql://\${USER_NAME}:\${SECRET}@localhost/\${NAME:-shop}", "MySQL / MariaDB app:- localhost:3306/shop")
  }

  fun `test spring files`() {
    check("application.yml", """
      spring:
        datasource:
          url: jdbc:postgresql://${'$'}{DB_HOST:localhost}:5432/orders?sslmode=require
          username: ${'$'}{DB_USER:orders}
          password: "secret1" # local only
        data:
          mongodb:
            uri: mongodb://m.lan:27017/events
          redis:
            host: r.lan
            port: 6379
        kafka:
          bootstrap-servers: k.lan:9092
        mail:
          host: smtp.lan
          port: 25
          username: x
    """, "PostgreSQL orders:secret1 localhost:5432/orders REQUIRE", "MongoDB :- m.lan:27017/events", "Redis :- r.lan:6379/", "Kafka :- k.lan:9092/")
    check("application.properties", """
      spring.datasource.url=jdbc:mysql://localhost:3306/shop?useSSL=false&serverTimezone=UTC
      spring.datasource.username=root
      spring.datasource.password=root12
      second.datasource.jdbc-url=jdbc:sqlserver://s.lan:1433;databaseName=crm;encrypt=true;trustServerCertificate=true
      second.datasource.username=sa
    """, "MySQL / MariaDB root:root12 localhost:3306/shop", "SQL Server sa:- s.lan:1433/crm REQUIRE")
  }

  fun `test other settings files`() {
    check("config.yaml", "database:\n  driver: postgres\n  host: db.lan\n  port: 5433\n  user: app\n  password: pw1234\n  name: shop\nserver:\n  host: web.lan\n  port: 8080",
          "PostgreSQL app:pw1234 db.lan:5433/shop")
    check("application.yaml", "spring:\n  data:\n    redis:\n      password: pw1234\n      cluster:\n        nodes:\n          - r1.lan:7001\n          - r2.lan:7002\nsentinel:\n  redis:\n    nodes:\n    - s1.lan:26379\n    - s2.lan:26379",
          "Redis :pw1234 r1.lan:7001,r2.lan:7002/")
    check("database.yml", "development:\n  adapter: postgresql\n  database: dev\n  host: a.lan\nproduction:\n  adapter: mysql2\n  database: live\n  username: app\n  host: b.lan",
          "PostgreSQL :- a.lan:5432/dev", "MySQL / MariaDB app:- b.lan:3306/live")
    check("config.toml", "[database]\nhost = \"db.lan\"\nport = 5432\nuser = \"app\"\ndbname = \"shop\"\n[web]\nhost = \"x.lan\"\nport = 80", "PostgreSQL app:- db.lan:5432/shop")
    check("appsettings.json", """{"ConnectionStrings": {"Main": "Server=sql.lan,1434;Database=crm;User Id=sa;Password={p;w};TrustServerCertificate=True", "Pg": "Host=pg.lan;Database=x;Username=u;Password=pw"}, "Url": "http://a.b"}""",
          "SQL Server sa:p;w sql.lan:1434/crm REQUIRE", "PostgreSQL u:pw pg.lan:5432/x")
    check("web.xml", "<property name=\"url\" value=\"jdbc:postgresql://x.lan/shop\"/>\n<property name=\"username\" value=\"a&amp;b\"/>", "PostgreSQL a&b:- x.lan:5432/shop")
  }

  fun `test compose file`() {
    check("docker-compose.yml", """
      services:
        web:
          image: shop
          environment:
            - DATABASE_URL=postgres://app:secret1@db:5432/shop
        db:
          image: postgres:17-alpine
          ports:
            - "127.0.0.1:${'$'}{PG_PORT:-55432}:5432"
          environment:
            POSTGRES_USER: app
            POSTGRES_PASSWORD: secret1
            POSTGRES_DB: shop
        cache:
          image: redis:7
          command: redis-server --requirepass hunter22
          ports: ["6380:6379"]
        worker:
          image: shop
          environment:
            MONGO: mongodb://mongo:27017/x
        mongo:
          image: mongo:7
          environment:
            MONGO_INITDB_ROOT_USERNAME: root
        kibana:
          image: docker.elastic.co/kibana/kibana:8.1.0
    """, "PostgreSQL app:secret1 localhost:55432/shop", "Redis :hunter22 localhost:6380/", "MongoDB root:- mongo:27017/ NOT_PUBLISHED")
    // The host of another file can be a service name.
    val context = ScanContext.of("DB_NAME=shop", listOf("services:\n  db:\n    image: postgres\n    ports:\n    - target: 5432\n      published: 5555"))
    check("main.go", "dsn := \"postgres://u:p@db/x\"", "PostgreSQL u:p localhost:5555/x", context = context)
    check("main.go", "dsn := \"postgres://u:p@other/x\"", "PostgreSQL u:p other:5432/x CONTAINER_HOST", context = context)
  }

  fun `test go`() {
    check("main.go", """
      // sql.Open("postgres", "postgres://old@old.lan/old")
      func main() {
        db, err := sql.Open("mysql", "root:pa:ss@tcp(127.0.0.1:3307)/shop?parseTime=true")
        pg := "host=localhost port=5433 user=app password='a b' dbname=crm sslmode=disable"
        rdb := redis.NewClient(&redis.Options{Addr: "localhost:6379", Password: "hunter22", DB: 3})
        w := &kafka.Writer{Addr: kafka.TCP("k1.lan:9092")}
        r := kafka.NewReader(kafka.ReaderConfig{Brokers: []string{"a.lan:9092", "b.lan:9093"}, Topic: "x"})
        m := options.Client().ApplyURI("mongodb://u:pw@localhost:27017/shop")
        http.ListenAndServe("localhost:8080", nil)
      }
    """, "MySQL / MariaDB root:pa:ss 127.0.0.1:3307/shop", "PostgreSQL app:a b localhost:5433/crm", "Redis :hunter22 localhost:6379/3",
          "Kafka :- k1.lan:9092/", "Kafka :- a.lan:9092,b.lan:9093/", "MongoDB u:pw mongodb://localhost:27017/shop?authSource=shop")
    none("main.go", "dsn := fmt.Sprintf(\"postgres://%s:%s@%s/%s\", user, pw, host, name)\nx := \"postgres://\" + host")
    check("config.go", "const (\n  dbHost = \"pg.lan\"\n  dbPort = 5432\n  dbUser = \"app\"\n  dbName = \"shop\"\n)\ndb, _ := sql.Open(\"postgres\", \"\")", "PostgreSQL app:- pg.lan:5432/shop")
  }

  fun `test php`() {
    check("db.php", """
      <?php
      # new PDO('mysql:host=old.lan;dbname=old');
      ${'$'}pdo = new PDO('mysql:host=localhost;port=3308;dbname=shop;charset=utf8', 'root', 'secret1');
      ${'$'}m = new mysqli("my.lan", "app", "pw1234", "crm");
      ${'$'}redis->connect('r.lan', 6379);
      ${'$'}smtp = ['host' => 'smtp.lan', 'port' => 25, 'username' => 'x'];
    """, "MySQL / MariaDB root:secret1 localhost:3308/shop", "MySQL / MariaDB app:pw1234 my.lan:3306/crm", "Redis :- r.lan:6379/")
    check("database.php", """
      <?php return ['connections' => [
        'mysql' => ['driver' => 'mysql', 'host' => env('DB_HOST', '127.0.0.1'), 'port' => env('DB_PORT', '3306'), 'database' => env('DB_DATABASE', 'shop'), 'username' => 'root', 'password' => env('DB_PASSWORD', '')],
        'pgsql' => ['driver' => 'pgsql', 'host' => env('PG_HOST')],
      ]];
    """, "MySQL / MariaDB root:- my.lan:3306/shop", context = ScanContext(mapOf("DB_HOST" to "my.lan")))
    check("wp-config.php", "<?php define('DB_NAME', 'wp'); define('DB_USER', 'wpuser'); define('DB_PASSWORD', 'pw1234'); define('DB_HOST', 'localhost'); // MySQL\n \$x = mysql_version();",
          "MySQL / MariaDB wpuser:pw1234 localhost:3306/wp", context = ScanContext())
  }

  fun `test php constants with a connection string`() {
    check("config.php", """
      <?php
      if(!defined('MONGO_STATS_HOST')) define('MONGO_STATS_HOST','mongodb://api-preprod-mongo01.shop.local:27017/?replicaSet=rs0');
      if (!defined('REDIS_HOST')) define('REDIS_HOST', 'r1.shop.local');
      defined('DB_DSN') or define('DB_DSN', 'mysql://app:secret1@my.shop.local/crm');
      const ES_HOST = 'http://es.shop.local:9200';
    """, "MongoDB :- mongodb://api-preprod-mongo01.shop.local:27017/?replicaSet=rs0", "Redis :- r1.shop.local:6379/",
          "MySQL / MariaDB app:secret1 my.shop.local:3306/crm", "Elasticsearch / OpenSearch :- es.shop.local:9200/")
    fun type(url: String) = ConnectionScanner.scan("a.php", "<?php define('X', '$url');").single().config.connectionType.name
    assertEquals("STAGING", type("mongodb://api-preprod-mongo01.shop.local:27017/?replicaSet=rs0"))
    assertEquals("PROD", type("mysql://u@db-prod-01.shop.local/crm"))
    assertEquals("NONE", type("mysql://u@products.shop.local/crm"))
  }

  fun `test java and kotlin`() {
    check("Db.java", """
      class Db {
        private static final String URL = "jdbc:postgresql://localhost:5432/shop";
        private static final String USER = "app";
        private static final String PASSWORD = "secret1";
        Connection a() { return DriverManager.getConnection("jdbc:mysql://my.lan/crm", "root", "pw1234"); }
        void b() { ds.setJdbcUrl("jdbc:mariadb://maria.lan:3307/x"); ds.setUsername("u"); ds.setPassword("p"); }
        Object c() { props.put("bootstrap.servers", "k.lan:9092"); return new Jedis("r.lan", 6380); }
      }
    """, "PostgreSQL app:secret1 localhost:5432/shop", "MySQL / MariaDB root:pw1234 my.lan:3306/crm", "MySQL / MariaDB u:p maria.lan:3307/x",
          "Kafka :- k.lan:9092/", "Redis :- r.lan:6380/")
    check("Db.kt", "val host: String = \"pg.lan\"\nval url = \"jdbc:postgresql://${'$'}host:5432/shop\"\nval b = DataSourceBuilder.create().url(\"jdbc:oracle:thin:scott/tiger1@//ora.lan:1521/FREE\").build()",
          "PostgreSQL :- pg.lan:5432/shop", "Oracle scott:tiger1 jdbc:oracle:thin:@//ora.lan:1521/FREE")
  }

  fun `test python and javascript`() {
    check("app.py", """
      conn = psycopg2.connect(
          host="localhost",
          port=5433,
          user="app",
          password=os.environ["DB_PASSWORD"],
          dbname="shop",
      )
      r = redis.Redis(host='r.lan', port=6379, db=1)
      DATABASES = {'default': {'ENGINE': 'django.db.backends.mysql', 'NAME': 'crm', 'USER': 'root', 'HOST': 'my.lan'}}
      e = create_engine("postgresql+asyncpg://u:pw@pg.lan/x")
      es = Elasticsearch("http://es.lan:9200")
      lite = sqlite3.connect("data/app.db")
    """, "PostgreSQL app:fromenv localhost:5433/shop", "Redis :- r.lan:6379/1", "MySQL / MariaDB root:- my.lan:3306/crm", "PostgreSQL u:pw pg.lan:5432/x",
          "Elasticsearch / OpenSearch :- es.lan:9200/", "SQLite :- /p/data/app.db",
          context = ScanContext(mapOf("DB_PASSWORD" to "fromenv"), sqliteFile = { "/p/$it" }))
    check("db.ts", """
      const pool = new Pool({ host: 'localhost', port: 5432, user: 'app', password: 'secret1', database: 'shop' });
      const c = mysql.createConnection({ host: process.env.DB_HOST || 'my.lan', user: 'root', database: 'crm' });
      const ds = new DataSource({ type: "postgres", host: "t.lan", username: "u", database: "d" });
      const kafka = new Kafka({ clientId: 'x', brokers: ['k.lan:9092'] });
      const redis = new Redis({ host: 'r.lan' });
      const server = { host: 'web.lan', port: 3000 };
      mongoose.connect(`mongodb+srv://u:p%40w@cluster0.abc.mongodb.net/shop?retryWrites=true`);
    """, "PostgreSQL app:secret1 localhost:5432/shop", "MySQL / MariaDB root:- my.lan:3306/crm", "PostgreSQL u:- t.lan:5432/d", "Kafka :- k.lan:9092/",
          "Redis :- r.lan:6379/", "MongoDB u:p@w mongodb+srv://cluster0.abc.mongodb.net/shop?retryWrites=true&authSource=shop")
  }

  fun `test texts that are no connection`() {
    none("compose.yml", "services:\n  web:\n    image: x\n    ports:\n      - 6379:6379 # redis")
    none("a.go", "ports := []string{\"9092:9092\"} // kafka")
    none("a.go", "x := \"postgres://user:pass@host:5432/db\"\ny := \"postgres://user:pass@example.com/db\"\n_(\"redis\")\nz := \"use postgres://u:p@h1/db here\"")
    none("a.ts", "const a = 'https://localhost:5432'; const s = { host: 'a.lan', port: 25, user: 'x' }; // mysql")
    none("c.py", "REDIS_URL = os.environ[\"REDIS_URL\"]\napp = Celery(\"celery_app\", broker=REDIS_URL)")
    none("README.md", "postgres://u:p@h1.lan/db")
    none("a.py", "SQLITE = 'sqlite:///:memory:'\ncon = sqlite3.connect('missing.db')")
    none(".env", "DATABASE_URL=postgres://<user>:<password>@<host>/<db>\nPOSTGRES_USER=app\nPOSTGRES_PASSWORD=pw1234\nKAFKA_SCHEMA_REGISTRY_URL=http://localhost:8081")
    none("a.rs", "fn f<'a>(x: &'a str) -> &'a str { x } // redis")
  }

  fun `test environment and template names`() {
    val prod = ConnectionScanner.scan(".env.production", "DATABASE_URL=postgres://a:b@p.lan/x").single().config
    assertEquals("PROD", prod.connectionType.name)
    assertTrue(prod.readOnly && prod.confirmWrites)
    assertTrue(ConnectionScanner.isTemplate(".env.example") && ConnectionScanner.isTemplate("config.sample.php") && !ConnectionScanner.isTemplate(".env.local"))
  }

  fun `test finds the saved connection`() {
    val found = ConnectionScanner.scan(".env", "DATABASE_URL=postgres://app:b@127.0.0.1:5432/shop").single().config
    fun saved(change: ConnectionConfig.() -> Unit) = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; change() }
    assertTrue(FoundConnection.sameTarget(found, saved { url = "postgresql://app:x@localhost:5432/shop" }))
    assertTrue(FoundConnection.sameTarget(found, saved { host = "localhost"; database = "shop" }))
    assertTrue(FoundConnection.sameTarget(found, saved { host = "localhost"; database = "shop"; user = "other" }))
    assertFalse(FoundConnection.sameTarget(found, saved { host = "localhost"; database = "crm" }))
    val mongo = ConnectionScanner.scan("a.php", "<?php define('M', 'mongodb://a.lan:27017,b.lan/?replicaSet=rs0');").single().config
    assertTrue(FoundConnection.sameTarget(mongo, saved { kind = DataKind.MONGODB; url = "mongodb://u:p@b.lan:27017,a.lan/shop" }))
    val elastic = ConnectionScanner.scan(".env", "ES_URL=https://elastic.lan").single().config
    assertEquals("elastic.lan:443 VERIFY", elastic.location() + " " + elastic.tlsMode)
    assertTrue(FoundConnection.sameTarget(elastic, saved { kind = DataKind.ELASTICSEARCH; host = "https://elastic.lan:443/"; port = 9200 }))
    assertFalse(FoundConnection.sameTarget(mongo, saved { kind = DataKind.MONGODB; url = "mongodb://c.lan/shop" }))
    assertFalse(FoundConnection.sameTarget(found, saved { host = "localhost"; port = 5433; database = "shop" }))
  }
}
