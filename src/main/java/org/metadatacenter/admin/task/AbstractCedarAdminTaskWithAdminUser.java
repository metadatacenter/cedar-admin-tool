package org.metadatacenter.admin.task;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.client5.http.fluent.Request;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.service.UserService;
import org.metadatacenter.util.http.HttpTimeouts;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.metadatacenter.constant.HttpConstants.HTTP_HEADER_AUTHORIZATION;

public abstract class AbstractCedarAdminTaskWithAdminUser extends AbstractCedarAdminTask {

  protected CedarUser adminUser;

  @Override
  public void init() {
    UserService userService = getNeoUserService();
    String adminUserApiKey = cedarConfig.getAdminUserConfig().getApiKey();
    try {
      adminUser = userService.findUserByApiKey(adminUserApiKey);
    } catch (Exception e) {
      out.error("Error while loading admin user by apiKey:" + masked(adminUserApiKey, 4));
    }
    if (adminUser == null) {
      out.error("Admin user not found by apiKey:" + masked(adminUserApiKey, 4));
      out.error("The requested task was not completed!");
    }
  }

  /** A server's answer to a POST: its status, its Location header if it sent one, and its body. */
  protected record Answer(int status, Optional<String> location, String body) {
  }

  protected Answer post(String url, Map<String, Object> requestMap) throws IOException {
    String authString = adminUser.getFirstApiKeyAuthHeader();
    Request request = Request.post(url)
        .bodyString(JsonMapper.STRICT_MAPPER.writeValueAsString(requestMap), ContentType.APPLICATION_JSON)
        .addHeader(HTTP_HEADER_AUTHORIZATION, authString);
    ClassicHttpResponse response = HttpTimeouts.BATCH.execute(request);
    Header location = response.getFirstHeader(HttpHeaders.LOCATION);
    String body;
    try {
      body = response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
    } catch (ParseException e) {
      throw new IOException("The answer to POST " + url + " could not be read", e);
    }
    return new Answer(response.getCode(), Optional.ofNullable(location).map(Header::getValue), body);
  }

  /**
   * Asks the resource server for a job it runs in the background, and reports what became of the request.
   *
   * <p>The server answers 202 when it has queued the job, with the address of the job's status in the Location
   * header, and 409 when a job is already running over the same index, with that job's address. Only 202 means
   * the job will run. The task returns as soon as the server answers; the job's progress is read from its
   * status address or the resource server's log.
   *
   * @return whether the server queued the job
   */
  protected boolean requestQueuedJob(String job, String url, Map<String, Object> requestMap) {
    out.info("Requesting " + job + ".");
    try {
      Answer answer = post(url, requestMap);
      Optional<String> status = answer.location().map(location -> URI.create(url).resolve(location).toString());
      if (answer.status() == HttpStatus.SC_ACCEPTED) {
        out.info("The resource server queued the " + job + "."
            + status.map(address -> " Its status is at " + address + ".").orElse(""));
        out.info("The resource server log reports its progress.");
        return true;
      }
      if (answer.status() == HttpStatus.SC_CONFLICT) {
        out.error("The resource server did not start the " + job + ", because another job is already running over"
            + " the same index." + status.map(address -> " Its status is at " + address + ".").orElse(""));
      } else {
        out.error("The resource server refused the " + job + " request. HTTP status code: " + answer.status());
      }
      serverMessage(answer.body()).ifPresent(out::error);
    } catch (Exception e) {
      out.error("Error while requesting the " + job, e);
    }
    out.error("The requested task was not completed!");
    return false;
  }

  /** The message of a CEDAR error body, or nothing when the body is not one. */
  private static Optional<String> serverMessage(String body) {
    try {
      JsonNode message = JsonMapper.STRICT_MAPPER.readTree(body).path("message");
      return message.isTextual() && !message.asText().isBlank() ? Optional.of(message.asText()) : Optional.empty();
    } catch (IOException | RuntimeException e) {
      return Optional.empty();
    }
  }

}
