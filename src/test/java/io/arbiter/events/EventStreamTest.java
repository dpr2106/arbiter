package io.arbiter.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.arbiter.db.DatabaseInitializer;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

class EventStreamTest {

	@Test
	void streamEndpointConnectsAndBroadcastsLiveEvents(@TempDir Path tempDir) throws Exception {
		Path dbPath = tempDir.resolve("sse-test.db");
		SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbPath, true);
		try {
			JdbcTemplate jdbc = new JdbcTemplate(ds);
			new DatabaseInitializer(jdbc).run(new DefaultApplicationArguments());

			EventBus eventBus = new EventBus(jdbc, new ObjectMapper());
			eventBus.run(new DefaultApplicationArguments());
			EventStreamService streamService = new EventStreamService(eventBus);
			streamService.start();
			try {
				EventController controller = new EventController(eventBus, streamService);
				MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

				MvcResult mvcResult = mockMvc.perform(get("/api/events/stream").accept(MediaType.TEXT_EVENT_STREAM))
						.andExpect(status().isOk())
						.andReturn();

				assertThat(streamService.activeSubscriberCount()).isEqualTo(1);
				eventBus.emit(
						ArbiterEventType.AGENT_CREATED,
						"sse-agent-1",
						null,
						tempDir.toString(),
						null,
						"Created agent via SSE test",
						null,
						Map.of("branch", "arbiter/sse-agent-1")
				);
				streamService.sendKeepalive();

				String sseOutput = mvcResult.getResponse().getContentAsString();
				assertThat(sseOutput).contains("event:connected");
				assertThat(sseOutput).contains("\"status\":\"LIVE\"");
				assertThat(sseOutput).contains("event:arbiter-event");
				assertThat(sseOutput).contains("sse-agent-1");
				assertThat(sseOutput).contains("Created agent via SSE test");
				assertThat(sseOutput).contains(":keepalive");
			} finally {
				streamService.stop();
				assertThat(streamService.activeSubscriberCount()).isZero();
			}
		} finally {
			ds.destroy();
		}
	}

}
