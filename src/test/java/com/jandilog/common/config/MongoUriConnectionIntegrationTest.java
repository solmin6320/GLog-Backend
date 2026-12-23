package com.jandilog.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration;
import org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.mongodb.core.MongoTemplate;

import com.jandilog.JandilogApplication;
import com.jandilog.testsupport.TcpRelay;
import com.mongodb.ConnectionString;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;

// 앱이 실제로 연결한 MongoDB 주소·DB 이름이 MONGODB_URI와 같은지 확인한다.
// 설정 키가 틀리면 앱은 오류 없이 localhost:27017에 붙는다. 기본값과 겹치지 않게 임의 포트(중계)와 임의 DB 이름을 쓴다
class MongoUriConnectionIntegrationTest {

	private static final String LOCAL_URI = "mongodb://localhost:27017/jandilog";

	private final String database = "jandilog_uri_" + UUID.randomUUID().toString().substring(0, 8);
	private ConnectionString realServer;
	private TcpRelay relay;
	private String uri;

	@BeforeEach
	void setUp() {
		// 테스트가 쓰는 MongoDB 주소. 앱과 같게 환경변수와 .env에서 찾는다
		StandardEnvironment environment = new StandardEnvironment();
		ConfigDataEnvironmentPostProcessor.applyTo(environment);
		realServer = new ConnectionString(environment.getProperty("MONGODB_URI", LOCAL_URI));
		ServerAddress server = new ServerAddress(realServer.getHosts().getFirst());
		relay = new TcpRelay(server.getHost(), server.getPort());
		uri = "mongodb://127.0.0.1:" + relay.port() + "/" + database;
	}

	@AfterEach
	void tearDown() throws Exception {
		relay.close();
		try (MongoClient client = MongoClients.create(realServer)) {
			client.getDatabase(database).drop();
		}
	}

	@Test
	void 앱_전체를_띄우면_MONGODB_URI의_주소와_DB에_연결한다() {
		try (ConfigurableApplicationContext context = new SpringApplicationBuilder(JandilogApplication.class)
				.run("--spring.profiles.active=test", "--server.port=0", "--MONGODB_URI=" + uri)) {
			assertConnectedToUri(context);
		}
	}

	@Test
	void 운영_프로필도_MONGODB_URI의_주소와_DB에_연결한다() {
		try (ConfigurableApplicationContext context = mongoOnly(MongoOnly.class)
				.run("--spring.profiles.active=prod", "--MONGODB_URI=" + uri)) {
			assertConnectedToUri(context);
		}
	}

	// 기본 설정이 운영 설정의 틀린 키를 가려 주지 않게 application-prod.yml만 읽는다
	@Test
	void 운영_설정_파일의_키만으로도_MONGODB_URI에_연결한다() {
		try (ConfigurableApplicationContext context = mongoOnly(MongoOnly.class)
				.run("--spring.config.name=application-prod", "--MONGODB_URI=" + uri)) {
			assertConnectedToUri(context);
		}
	}

	// 검증이 다른 키를 읽으면 "비어 있어요"로 막히므로 TLS 메시지까지 본다
	@Test
	void 운영_기동_검증은_클라이언트와_같은_MONGODB_URI를_본다() {
		String[] args = {"--spring.profiles.active=prod", "--MONGODB_URI=" + uri,
				"--BACKEND_BASE_URL=https://api.example.com", "--WEB_BASE_URL=https://jandi.example.com",
				"--REDIS_SSL=true", "--JWT_SECRET=test-only-jwt-secret-key-0123456789-abcdefghijklmnopqrstuvwxyz"};

		assertThatThrownBy(() -> mongoOnly(MongoWithProdValidator.class).run(args).close())
				.hasRootCauseMessage("MONGODB_URI는 운영에서 TLS를 써야 해요 (mongodb+srv:// 또는 tls=true)");
	}

	private static SpringApplicationBuilder mongoOnly(Class<?> source) {
		return new SpringApplicationBuilder(source).web(WebApplicationType.NONE);
	}

	// 설정 값이 아니라 서버 응답과 드라이버가 붙어 있는 주소를 본다
	private void assertConnectedToUri(ConfigurableApplicationContext context) {
		Document stats = context.getBean(MongoTemplate.class).executeCommand("{ dbStats: 1 }");
		assertThat(stats.getString("db")).isEqualTo(database);

		assertThat(context.getBean(MongoClient.class).getClusterDescription().getServerDescriptions())
				.singleElement()
				.satisfies(server -> {
					assertThat(server.isOk()).isTrue();
					assertThat(server.getAddress()).isEqualTo(new ServerAddress("127.0.0.1", relay.port()));
				});
		assertThat(relay.acceptedConnections()).isPositive();
	}

	// 운영 설정은 TLS가 필수라 로컬에서 앱 전체를 띄울 수 없어 MongoDB 연결만 올린다
	@Configuration
	@ImportAutoConfiguration({MongoAutoConfiguration.class, DataMongoAutoConfiguration.class})
	@Import(MongoTimeoutConfig.class)
	static class MongoOnly {
	}

	@Configuration
	@EnableConfigurationProperties({AuthProperties.class, ServerProperties.class})
	@Import({MongoOnly.class, ProdProfileValidator.class})
	static class MongoWithProdValidator {
	}

}
