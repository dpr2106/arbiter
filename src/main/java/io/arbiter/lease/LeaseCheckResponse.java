package io.arbiter.lease;

/**
 * Response returned by {@code POST /api/leases/check}.
 */
public record LeaseCheckResponse(
		String decision,
		LeaseRecord lease,
		ConflictDetail conflict
) {

	public record ConflictDetail(
			String ownerAgentId,
			String ownerRange,
			int ownerStartLine,
			int ownerEndLine,
			String collidingAgentId,
			String collidingRange,
			String repoPath,
			String filePath
	) {
	}

	public static LeaseCheckResponse allowed(LeaseRecord lease) {
		return new LeaseCheckResponse("ALLOWED", lease, null);
	}

	public static LeaseCheckResponse conflict(
			LeaseRecord owner,
			String collidingAgentId,
			String collidingRange,
			String repoPath,
			String filePath
	) {
		String ownerRange = new DiffHunkParser.LineRange(owner.startLine(), owner.endLine()).format();
		return new LeaseCheckResponse(
				"CONFLICT",
				null,
				new ConflictDetail(
						owner.agentId(),
						ownerRange,
						owner.startLine(),
						owner.endLine(),
						collidingAgentId,
						collidingRange,
						repoPath,
						filePath
				)
		);
	}

}
