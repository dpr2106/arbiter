package io.arbiter.worktree;

import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates worktree validation, conflict, missing-resource, and timeout errors into clean HTTP responses.
 */
@RestControllerAdvice(basePackageClasses = AgentController.class)
public class WorktreeExceptionHandler {

	public record ErrorResponse(
			int status,
			String error,
			String message,
			Instant timestamp
	) {
	}

	@ExceptionHandler(WorktreeException.class)
	public ResponseEntity<ErrorResponse> handleWorktreeException(WorktreeException ex) {
		HttpStatus status = ex.getStatus();
		return ResponseEntity.status(status).body(new ErrorResponse(
				status.value(),
				status.getReasonPhrase(),
				ex.getMessage(),
				Instant.now()
		));
	}

	@ExceptionHandler(HttpMessageNotReadableException.class)
	public ResponseEntity<ErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex) {
		HttpStatus status = HttpStatus.BAD_REQUEST;
		return ResponseEntity.status(status).body(new ErrorResponse(
				status.value(),
				status.getReasonPhrase(),
				"Malformed JSON request body",
				Instant.now()
		));
	}

}
