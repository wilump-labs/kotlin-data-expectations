package io.github.kdataexpectations.trino

import io.trino.jdbc.TrinoDataSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.TrinoContainer
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

internal class TrinoIcebergFixture private constructor(
    val jdbcUrl: String,
    val restUrl: String,
    private val rest: GenericContainer<*>,
    private val metadataProxy: GenericContainer<*>,
    private val resources: List<AutoCloseable>,
) : AutoCloseable {
    val writer = dataSource(WRITER_USER)
    val reader = dataSource(READER_USER)
    val denied = dataSource(DENIED_USER)
    val metadataProxyLogs: String get() = metadataProxy.logs

    fun dataSource(user: String, schema: String? = null): DataSource = TrinoDataSource().apply {
        setUrl(jdbcUrl)
        setUser(user)
        setCatalog(CATALOG)
        setSchema(schema)
    }

    fun createSchema(): String {
        val schema = "fixture_" + UUID.randomUUID().toString().replace("-", "")
        writer.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE SCHEMA $CATALOG.$schema") }
        }
        return schema
    }

    fun stopCatalog() = rest.stop()

    override fun close() = closeResources(resources)

    companion object {
        const val CATALOG = "iceberg"
        const val DENIED_CATALOG = "iceberg_denied"
        const val WRITER_USER = "fixture_admin"
        const val READER_USER = "fixture_reader"
        const val DENIED_USER = "fixture_denied"

        private const val STORAGE_IMAGE = "chrislusf/seaweedfs:4.05"
        private const val AWS_CLI_IMAGE = "amazon/aws-cli:2.27.41"
        private const val REST_IMAGE = "apache/iceberg-rest-fixture:1.10.0"
        private const val METADATA_PROXY_IMAGE = "nginx:1.28.0-alpine"
        private const val TRINO_IMAGE = "trinodb/trino:477"
        private const val REST_ENDPOINT = "http://iceberg-rest:8181"
        private const val DENIED_REST_ENDPOINT = "http://iceberg-denied:8080"
        private const val STORAGE_ENDPOINT = "http://object-store:8333"
        private const val WAREHOUSE = "s3://warehouse/"
        private const val ACCESS_KEY = "fixture-access"
        private const val SECRET_KEY = "fixture-secret"
        private const val REGION = "us-east-1"
        private const val NO_PROXY = "localhost,127.0.0.1,::1,object-store,iceberg-rest,iceberg-denied"

        private val warehouseEnvironment = mapOf(
            "AWS_ACCESS_KEY_ID" to ACCESS_KEY,
            "AWS_SECRET_ACCESS_KEY" to SECRET_KEY,
            "AWS_REGION" to REGION,
            "NO_PROXY" to NO_PROXY,
            "no_proxy" to NO_PROXY,
        )

        fun start(legacyDecimalArithmetic: Boolean = true): TrinoIcebergFixture {
            val network = Network.newNetwork()
            val resources = mutableListOf<AutoCloseable>(network)
            try {
                val storage = FixtureContainer(STORAGE_IMAGE)
                    .withNetwork(network)
                    .withNetworkAliases("object-store")
                    .withEnv(warehouseEnvironment)
                    .withTmpFs(mapOf("/data" to "rw"))
                    .withCommand("mini", "-dir=/data", "-ip=object-store", "-ip.bind=0.0.0.0")
                resources += storage
                storage.start()

                initializeBucket(network)

                val rest = FixtureContainer(REST_IMAGE)
                    .withNetwork(network)
                    .withNetworkAliases("iceberg-rest")
                    .withExposedPorts(8181)
                    .withEnv(warehouseEnvironment)
                    .withEnv("CATALOG_WAREHOUSE", WAREHOUSE)
                    .withEnv("CATALOG_IO__IMPL", "org.apache.iceberg.aws.s3.S3FileIO")
                    .withEnv("CATALOG_S3_ENDPOINT", STORAGE_ENDPOINT)
                    .withEnv("CATALOG_S3_PATH__STYLE__ACCESS", "true")
                    .waitingFor(Wait.forHttp("/v1/config").forPort(8181).withStartupTimeout(Duration.ofMinutes(2)))
                resources += rest
                rest.start()

                val metadataProxy = FixtureContainer(METADATA_PROXY_IMAGE)
                    .withNetwork(network)
                    .withNetworkAliases("iceberg-denied")
                    .withCopyToContainer(Transferable.of(metadataProxyConfiguration), "/etc/nginx/nginx.conf")
                    .waitingFor(Wait.forLogMessage(".*start worker process [0-9]+\\n", 1))
                resources += metadataProxy
                metadataProxy.start()

                val trino = TrinoContainer(TRINO_IMAGE)
                    .withNetwork(network)
                    .withUsername(WRITER_USER)
                    .withEnv("NO_PROXY", NO_PROXY)
                    .withEnv("no_proxy", NO_PROXY)
                    .withStartupTimeoutSeconds(180)
                    .withCopyToContainer(
                        Transferable.of(serverConfiguration(legacyDecimalArithmetic)),
                        "/etc/trino/config.properties",
                    )
                    .withCopyToContainer(
                        Transferable.of(catalogConfiguration(REST_ENDPOINT)),
                        "/etc/trino/catalog/$CATALOG.properties",
                    )
                    .withCopyToContainer(
                        Transferable.of(catalogConfiguration(DENIED_REST_ENDPOINT)),
                        "/etc/trino/catalog/$DENIED_CATALOG.properties",
                    )
                    .withCopyToContainer(Transferable.of(accessConfiguration), "/etc/trino/access-control.properties")
                    .withCopyToContainer(Transferable.of(accessRules), "/etc/trino/access-rules.json")
                resources += trino
                trino.start()

                return TrinoIcebergFixture(
                    jdbcUrl = "jdbc:trino://${trino.host}:${trino.getMappedPort(8080)}?timezone=UTC",
                    restUrl = "http://${rest.host}:${rest.getMappedPort(8181)}",
                    rest = rest,
                    metadataProxy = metadataProxy,
                    resources = resources.toList(),
                )
            } catch (error: Throwable) {
                closeResources(resources, error)
                throw error
            }
        }

        private fun initializeBucket(network: Network) {
            FixtureContainer(AWS_CLI_IMAGE)
                .withNetwork(network)
                .withEnv(warehouseEnvironment)
                .withEnv("AWS_EC2_METADATA_DISABLED", "true")
                .withEnv("AWS_MAX_ATTEMPTS", "2")
                .withCreateContainerCmdModifier { it.withEntrypoint("/bin/sh", "-ec") }
                .withCommand(*arrayOf(bucketInitializer))
                .withStartupCheckStrategy(OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(2)))
                .use { it.start() }
        }

        private fun closeResources(resources: List<AutoCloseable>, initialFailure: Throwable? = null) {
            var failure = initialFailure
            for (resource in resources.asReversed()) {
                try {
                    resource.close()
                } catch (error: Throwable) {
                    if (failure == null) failure = error else failure.addSuppressed(error)
                }
            }
            if (initialFailure == null) failure?.let { throw it }
        }

        private val bucketInitializer = """
            attempt=0
            aws_s3api() {
              aws --endpoint-url $STORAGE_ENDPOINT --region $REGION --cli-connect-timeout 3 --cli-read-timeout 3 s3api "${'$'}@"
            }
            until aws_s3api list-buckets >/dev/null 2>&1; do
              attempt=${'$'}((attempt+1))
              if [ "${'$'}attempt" -ge 30 ]; then aws_s3api list-buckets; exit 1; fi
              sleep 2
            done
            aws_s3api create-bucket --bucket warehouse
        """.trimIndent()

        private fun serverConfiguration(legacyDecimalArithmetic: Boolean) = """
            coordinator=true
            node-scheduler.include-coordinator=true
            http-server.http.port=8080
            discovery.uri=http://localhost:8080
            catalog.management=static
            deprecated.legacy-arithmetic-decimal-operators=$legacyDecimalArithmetic
        """.trimIndent()

        private fun catalogConfiguration(restEndpoint: String) = """
            connector.name=iceberg
            iceberg.catalog.type=rest
            iceberg.rest-catalog.uri=$restEndpoint
            iceberg.rest-catalog.warehouse=$WAREHOUSE
            iceberg.expire-snapshots.min-retention=0s
            fs.native-s3.enabled=true
            s3.endpoint=$STORAGE_ENDPOINT
            s3.region=$REGION
            s3.path-style-access=true
            s3.aws-access-key=$ACCESS_KEY
            s3.aws-secret-key=$SECRET_KEY
        """.trimIndent()

        private val metadataProxyConfiguration = """
            worker_processes 1;
            error_log /dev/stderr notice;
            events { worker_connections 128; }
            http {
              log_format fixture '${'$'}status ${'$'}request_method ${'$'}uri';
              access_log /dev/stdout fixture;
              server {
                listen 8080;
                location = /v1/config { proxy_pass $REST_ENDPOINT; }
                location / {
                  default_type application/json;
                  return 403 '{"error":{"message":"Fixture denies Iceberg metadata access","type":"NotAuthorizedException","code":403}}';
                }
              }
            }
        """.trimIndent()

        private val accessConfiguration = """
            access-control.name=file
            security.config-file=/etc/trino/access-rules.json
        """.trimIndent()

        private val accessRules = """
            {
              "catalogs": [
                {"user": "$WRITER_USER", "allow": "all"},
                {"user": "$READER_USER", "catalog": "($CATALOG|system)", "allow": "read-only"},
                {"allow": "none"}
              ]
            }
        """.trimIndent()
    }
}

private class FixtureContainer(image: String) : GenericContainer<FixtureContainer>(image)
