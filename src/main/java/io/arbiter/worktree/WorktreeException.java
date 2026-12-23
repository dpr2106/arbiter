package io.arbiter.worktree;

import org.springframework.http.HttpStatus;

/**
 * Domain exception carrying an explicit HTTP status code for worktree operations.
 */
public class WorktreeException extends RuntimeException {

	private final HttpStatus status;

	public WorktreeException(HttpStatus status, String message) {
		super(message);
		this.status = status;
	}

	public WorktreeException(HttpStatus status, String message, Throwable cause) {
		super(message, cause);
		this.status = status;
	}

	public HttpStatus getStatus() {
		return status;
	}

}
