package io.arbiter.semantic;

import io.arbiter.lease.LeaseRegistry;
import io.arbiter.worktree.AgentDeletedEvent;
import io.arbiter.worktree.AgentDeletingEvent;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Thread-safe registry of SQLite-backed symbol leases, active signature changes,
 * and cross-file dependency edges per agent worktree.
 */
@Service
@Order(110)
public class SymbolLeaseRegistry implements ApplicationRunner {

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate transactionTemplate;

	private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
	private final ConcurrentHashMap<FileKey, List<SymbolLeaseRecord>> leasesByFile = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<RepoAgentKey, List<SignatureChange>> signatureChangesByAgent = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<RepoAgentKey, List<DependencyEdge>> dependencyEdgesByAgent = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<AgentFileKey, String> diffSnippetsByAgentFile = new ConcurrentHashMap<>();

	@Autowired
	public SymbolLeaseRegistry(
			JdbcTemplate jdbcTemplate,
			PlatformTransactionManager transactionManager
	) {
		this.jdbcTemplate = jdbcTemplate;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
	}

	public SymbolLeaseRegistry(JdbcTemplate jdbcTemplate) {
		this(jdbcTemplate, createTransactionManager(jdbcTemplate));
	}

	private static PlatformTransactionManager createTransactionManager(JdbcTemplate jdbcTemplate) {
		DataSource dataSource = Objects.requireNonNull(
				jdbcTemplate.getDataSource(),
				"JdbcTemplate DataSource must not be null"
		);
		return new DataSourceTransactionManager(dataSource);
	}

	@Override
	public void run(ApplicationArguments args) {
		hydrateFromDatabase();
	}

	public void hydrateFromDatabase() {
		lock.writeLock().lock();
		try {
			leasesByFile.clear();
			signatureChangesByAgent.clear();
			dependencyEdgesByAgent.clear();
			diffSnippetsByAgentFile.clear();

			List<SymbolLeaseRecord> rows = jdbcTemplate.query(
					"""
					SELECT s.symbol_lease_id, s.agent_id, s.repo_path, s.file_path, s.symbol_name,
					       s.symbol_kind, s.signature, s.param_count, s.start_line, s.end_line, s.updated_at
					FROM symbol_leases s
					INNER JOIN agents a ON s.agent_id = a.agent_id
					WHERE a.status = 'ACTIVE'
					ORDER BY s.updated_at ASC
					""",
					SymbolLeaseRegistry::mapRow
			);
			for (SymbolLeaseRecord row : rows) {
				String normRepo = LeaseRegistry.normalizeRepoPath(row.repoPath());
				String displayFile = LeaseRegistry.normalizeFilePath(normRepo, row.filePath());
				FileKey key = new FileKey(normRepo, LeaseRegistry.normalizeFileKey(normRepo, displayFile));
				SymbolLeaseRecord normalized = new SymbolLeaseRecord(
						row.symbolLeaseId(),
						row.agentId(),
						normRepo,
						displayFile,
						row.symbolName(),
						row.symbolKind(),
						row.signature(),
						row.paramCount(),
						row.startLine(),
						row.endLine(),
						row.updatedAt()
				);
				leasesByFile.computeIfAbsent(key, ignored -> new ArrayList<>()).add(normalized);
			}

			jdbcTemplate.query(
					"""
					SELECT sc.agent_id, sc.repo_path, sc.file_path, sc.symbol_name, sc.qualified_name,
					       sc.previous_signature, sc.current_signature, sc.previous_param_count,
					       sc.current_param_count, sc.change_kind, sc.start_line, sc.end_line, sc.diff_snippet,
					       sc.previous_min_param_count, sc.current_min_param_count
					FROM signature_changes sc
					INNER JOIN agents a ON sc.agent_id = a.agent_id
					WHERE a.status = 'ACTIVE'
					""",
					(rs) -> {
						String agentId = rs.getString("agent_id");
						String normRepo = LeaseRegistry.normalizeRepoPath(rs.getString("repo_path"));
						String displayFile = LeaseRegistry.normalizeFilePath(normRepo, rs.getString("file_path"));
						int prevMax = rs.getInt("previous_param_count");
						int curMax = rs.getInt("current_param_count");
						SignatureChange change = new SignatureChange(
								displayFile,
								rs.getString("symbol_name"),
								rs.getString("qualified_name"),
								rs.getString("previous_signature"),
								rs.getString("current_signature"),
								prevMax,
								curMax,
								SignatureChange.ChangeKind.valueOf(rs.getString("change_kind")),
								rs.getInt("start_line"),
								rs.getInt("end_line"),
								rs.getInt("previous_min_param_count"),
								rs.getInt("current_min_param_count")
						);
						RepoAgentKey raKey = new RepoAgentKey(normRepo, agentId);
						signatureChangesByAgent.computeIfAbsent(raKey, ignored -> new ArrayList<>()).add(change);
						String diffSnippet = rs.getString("diff_snippet");
						if (diffSnippet != null && !diffSnippet.isBlank()) {
							FileKey fileKey = new FileKey(normRepo, LeaseRegistry.normalizeFileKey(normRepo, displayFile));
							diffSnippetsByAgentFile.putIfAbsent(new AgentFileKey(agentId, fileKey), diffSnippet);
						}
					}
			);

			jdbcTemplate.query(
					"""
					SELECT de.repo_path, de.caller_agent_id, de.caller_file_path, de.callee_file_path,
					       de.symbol_name, de.arg_count, de.line_number, de.diff_snippet
					FROM dependency_edges de
					INNER JOIN agents a ON de.caller_agent_id = a.agent_id
					WHERE a.status = 'ACTIVE'
					""",
					(rs) -> {
						String callerId = rs.getString("caller_agent_id");
						String normRepo = LeaseRegistry.normalizeRepoPath(rs.getString("repo_path"));
						String callerFile = LeaseRegistry.normalizeFilePath(normRepo, rs.getString("caller_file_path"));
						String rawCallee = rs.getString("callee_file_path");
						String calleeFile = rawCallee != null && !rawCallee.isBlank()
								? LeaseRegistry.normalizeFilePath(normRepo, rawCallee)
								: null;
						DependencyEdge edge = new DependencyEdge(
								normRepo,
								callerId,
								callerFile,
								calleeFile,
								rs.getString("symbol_name"),
								rs.getInt("arg_count"),
								rs.getInt("line_number")
						);
						RepoAgentKey raKey = new RepoAgentKey(normRepo, callerId);
						dependencyEdgesByAgent.computeIfAbsent(raKey, ignored -> new ArrayList<>()).add(edge);
						String diffSnippet = rs.getString("diff_snippet");
						if (diffSnippet != null && !diffSnippet.isBlank()) {
							FileKey fileKey = new FileKey(normRepo, LeaseRegistry.normalizeFileKey(normRepo, callerFile));
							diffSnippetsByAgentFile.putIfAbsent(new AgentFileKey(callerId, fileKey), diffSnippet);
						}
					}
			);

			// Freeze lists after hydration so readers see immutable snapshots.
			signatureChangesByAgent.replaceAll((k, v) -> List.copyOf(v));
			dependencyEdgesByAgent.replaceAll((k, v) -> List.copyOf(v));
		} finally {
			lock.writeLock().unlock();
		}
	}

	public void replaceAgentFileSymbolLeases(
			String agentId,
			String repoPath,
			String filePath,
			List<SymbolDefinition> touchedSymbols,
			String diffSnippet
	) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String displayFile = LeaseRegistry.normalizeFilePath(normRepo, filePath);
		FileKey fileKey = new FileKey(normRepo, LeaseRegistry.normalizeFileKey(normRepo, displayFile));

		lock.writeLock().lock();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				removeAgentFileLeasesInternal(agentId, fileKey);
				if (diffSnippet != null && !diffSnippet.isBlank()) {
					diffSnippetsByAgentFile.put(new AgentFileKey(agentId, fileKey), diffSnippet);
				}

				if (touchedSymbols == null || touchedSymbols.isEmpty()) {
					return;
				}
				String now = Instant.now().toString();
				List<SymbolLeaseRecord> inserted = new ArrayList<>(touchedSymbols.size());
				for (SymbolDefinition sym : touchedSymbols) {
					SymbolLeaseRecord record = new SymbolLeaseRecord(
							UUID.randomUUID().toString(),
							agentId,
							normRepo,
							displayFile,
							sym.qualifiedName(),
							sym.kind().name(),
							sym.signature(),
							sym.paramCount(),
							sym.startLine(),
							sym.endLine(),
							now
					);
					jdbcTemplate.update(
							"""
							INSERT INTO symbol_leases (
								symbol_lease_id, agent_id, repo_path, file_path, symbol_name,
								symbol_kind, signature, param_count, start_line, end_line, updated_at
							) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
							""",
							record.symbolLeaseId(),
							record.agentId(),
							record.repoPath(),
							record.filePath(),
							record.symbolName(),
							record.symbolKind(),
							record.signature(),
							record.paramCount(),
							record.startLine(),
							record.endLine(),
							record.updatedAt()
					);
					inserted.add(record);
				}
				leasesByFile.compute(fileKey, (ignored, existing) -> {
					List<SymbolLeaseRecord> combined = existing != null ? new ArrayList<>(existing) : new ArrayList<>();
					combined.addAll(inserted);
					return combined;
				});
			});
		} finally {
			lock.writeLock().unlock();
		}
	}

	public void replaceAgentSignatureChangesAndDependencies(
			String agentId,
			String repoPath,
			List<SignatureChange> signatureChanges,
			List<DependencyEdge> dependencyEdges
	) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		RepoAgentKey key = new RepoAgentKey(normRepo, agentId);

		lock.writeLock().lock();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				jdbcTemplate.update(
						"DELETE FROM signature_changes WHERE agent_id = ? AND repo_path = ?",
						agentId,
						normRepo
				);
				jdbcTemplate.update(
						"DELETE FROM dependency_edges WHERE caller_agent_id = ? AND repo_path = ?",
						agentId,
						normRepo
				);

				if (signatureChanges != null) {
					for (SignatureChange sc : signatureChanges) {
						String diffSnippet = diffSnippetsByAgentFile.get(new AgentFileKey(
								agentId,
								new FileKey(normRepo, LeaseRegistry.normalizeFileKey(normRepo, sc.filePath()))
						));
						jdbcTemplate.update(
								"""
								INSERT INTO signature_changes (
									signature_change_id, agent_id, repo_path, file_path, symbol_name, qualified_name,
									previous_signature, current_signature, previous_param_count, current_param_count,
									change_kind, start_line, end_line, diff_snippet,
									previous_min_param_count, current_min_param_count
								) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
								""",
								UUID.randomUUID().toString(),
								agentId,
								normRepo,
								sc.filePath(),
								sc.symbolName(),
								sc.qualifiedName(),
								sc.previousSignature(),
								sc.currentSignature(),
								sc.previousParamCount(),
								sc.currentParamCount(),
								sc.changeKind().name(),
								sc.startLine(),
								sc.endLine(),
								diffSnippet,
								sc.previousMinParamCount(),
								sc.currentMinParamCount()
						);
					}
				}

				if (dependencyEdges != null) {
					for (DependencyEdge edge : dependencyEdges) {
						String diffSnippet = diffSnippetsByAgentFile.get(new AgentFileKey(
								agentId,
								new FileKey(normRepo, LeaseRegistry.normalizeFileKey(normRepo, edge.callerFilePath()))
						));
						jdbcTemplate.update(
								"""
								INSERT INTO dependency_edges (
									edge_id, repo_path, caller_agent_id, caller_file_path, callee_file_path,
									symbol_name, arg_count, line_number, diff_snippet
								) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
								""",
								UUID.randomUUID().toString(),
								normRepo,
								agentId,
								edge.callerFilePath(),
								edge.calleeFilePath(),
								edge.symbolName(),
								edge.argCount(),
								edge.lineNumber(),
								diffSnippet
						);
					}
				}
			});

			if (signatureChanges == null || signatureChanges.isEmpty()) {
				signatureChangesByAgent.remove(key);
			} else {
				signatureChangesByAgent.put(key, List.copyOf(signatureChanges));
			}

			if (dependencyEdges == null || dependencyEdges.isEmpty()) {
				dependencyEdgesByAgent.remove(key);
			} else {
				dependencyEdgesByAgent.put(key, List.copyOf(dependencyEdges));
			}
		} finally {
			lock.writeLock().unlock();
		}
	}

	public void removeAgentFileState(String agentId, String repoPath, String filePath) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String fileKeyStr = LeaseRegistry.normalizeFileKey(normRepo, filePath);
		FileKey fileKey = new FileKey(normRepo, fileKeyStr);

		lock.writeLock().lock();
		try {
			transactionTemplate.executeWithoutResult(status -> {
				removeAgentFileLeasesInternal(agentId, fileKey);
				if (LeaseRegistry.isCaseInsensitivePath(normRepo)) {
					jdbcTemplate.update(
							"DELETE FROM signature_changes WHERE agent_id = ? AND repo_path = ? AND LOWER(file_path) = ?",
							agentId,
							normRepo,
							fileKeyStr.toLowerCase(java.util.Locale.ROOT)
					);
					jdbcTemplate.update(
							"DELETE FROM dependency_edges WHERE caller_agent_id = ? AND repo_path = ? AND LOWER(caller_file_path) = ?",
							agentId,
							normRepo,
							fileKeyStr.toLowerCase(java.util.Locale.ROOT)
					);
				} else {
					jdbcTemplate.update(
							"DELETE FROM signature_changes WHERE agent_id = ? AND repo_path = ? AND file_path = ?",
							agentId,
							normRepo,
							fileKeyStr
					);
					jdbcTemplate.update(
							"DELETE FROM dependency_edges WHERE caller_agent_id = ? AND repo_path = ? AND caller_file_path = ?",
							agentId,
							normRepo,
							fileKeyStr
					);
				}
			});
			diffSnippetsByAgentFile.remove(new AgentFileKey(agentId, fileKey));

			RepoAgentKey raKey = new RepoAgentKey(normRepo, agentId);
			List<SignatureChange> sigs = signatureChangesByAgent.get(raKey);
			if (sigs != null) {
				List<SignatureChange> filteredSigs = sigs.stream()
						.filter(sc -> !LeaseRegistry.normalizeFileKey(normRepo, sc.filePath()).equals(fileKeyStr))
						.toList();
				if (filteredSigs.isEmpty()) {
					signatureChangesByAgent.remove(raKey);
				} else {
					signatureChangesByAgent.put(raKey, filteredSigs);
				}
			}

			List<DependencyEdge> edges = dependencyEdgesByAgent.get(raKey);
			if (edges != null) {
				List<DependencyEdge> filteredEdges = edges.stream()
						.filter(edge -> !LeaseRegistry.normalizeFileKey(normRepo, edge.callerFilePath()).equals(fileKeyStr))
						.toList();
				if (filteredEdges.isEmpty()) {
					dependencyEdgesByAgent.remove(raKey);
				} else {
					dependencyEdgesByAgent.put(raKey, filteredEdges);
				}
			}
		} finally {
			lock.writeLock().unlock();
		}
	}

	public List<SymbolLeaseRecord> findOtherAgentSymbolLeasesForFile(
			String currentAgentId,
			String repoPath,
			String filePath
	) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String fileKeyStr = LeaseRegistry.normalizeFileKey(normRepo, filePath);
		FileKey fileKey = new FileKey(normRepo, fileKeyStr);
		java.util.Set<String> activeAgents = fetchActiveAgentIds();
		lock.readLock().lock();
		try {
			return leasesByFile.getOrDefault(fileKey, List.of()).stream()
					.filter(lease -> !lease.agentId().equals(currentAgentId)
							&& activeAgents.contains(lease.agentId()))
					.toList();
		} finally {
			lock.readLock().unlock();
		}
	}

	public Map<String, List<SignatureChange>> findOtherAgentSignatureChangesInRepo(
			String currentAgentId,
			String repoPath
	) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		java.util.Set<String> activeAgents = fetchActiveAgentIds();
		lock.readLock().lock();
		try {
			Map<String, List<SignatureChange>> result = new java.util.LinkedHashMap<>();
			for (Map.Entry<RepoAgentKey, List<SignatureChange>> entry : signatureChangesByAgent.entrySet()) {
				String otherId = entry.getKey().agentId();
				if (entry.getKey().repoPath().equals(normRepo)
						&& !otherId.equals(currentAgentId)
						&& activeAgents.contains(otherId)) {
					result.put(otherId, entry.getValue());
				}
			}
			return Map.copyOf(result);
		} finally {
			lock.readLock().unlock();
		}
	}

	public Map<String, List<DependencyEdge>> findOtherAgentDependencyEdgesInRepo(
			String currentAgentId,
			String repoPath
	) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		java.util.Set<String> activeAgents = fetchActiveAgentIds();
		lock.readLock().lock();
		try {
			Map<String, List<DependencyEdge>> result = new java.util.LinkedHashMap<>();
			for (Map.Entry<RepoAgentKey, List<DependencyEdge>> entry : dependencyEdgesByAgent.entrySet()) {
				String otherId = entry.getKey().agentId();
				if (entry.getKey().repoPath().equals(normRepo)
						&& !otherId.equals(currentAgentId)
						&& activeAgents.contains(otherId)) {
					result.put(otherId, entry.getValue());
				}
			}
			return Map.copyOf(result);
		} finally {
			lock.readLock().unlock();
		}
	}

	private java.util.Set<String> fetchActiveAgentIds() {
		return new java.util.HashSet<>(jdbcTemplate.query(
				"SELECT agent_id FROM agents WHERE status = 'ACTIVE'",
				(rs, rowNum) -> rs.getString("agent_id")
		));
	}

	public String getDiffSnippet(String agentId, String repoPath, String filePath) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		String fileKeyStr = LeaseRegistry.normalizeFileKey(normRepo, filePath);
		return diffSnippetsByAgentFile.get(new AgentFileKey(agentId, new FileKey(normRepo, fileKeyStr)));
	}

	public boolean hasSignatureChange(String agentId, String repoPath, String symbolName) {
		String normRepo = LeaseRegistry.normalizeRepoPath(repoPath);
		lock.readLock().lock();
		try {
			return signatureChangesByAgent.getOrDefault(new RepoAgentKey(normRepo, agentId), List.of()).stream()
					.anyMatch(sc -> sc.symbolName().equals(symbolName) || sc.qualifiedName().equals(symbolName));
		} finally {
			lock.readLock().unlock();
		}
	}

	public List<SymbolLeaseRecord> listSymbolLeases(String repoPathFilter) {
		String normFilter = normalizeOptionalRepo(repoPathFilter);
		lock.readLock().lock();
		try {
			List<SymbolLeaseRecord> out = new ArrayList<>();
			for (List<SymbolLeaseRecord> bucket : leasesByFile.values()) {
				for (SymbolLeaseRecord record : bucket) {
					if (normFilter == null || record.repoPath().equals(normFilter)) {
						out.add(record);
					}
				}
			}
			out.sort(Comparator.comparing(SymbolLeaseRecord::updatedAt).reversed());
			return List.copyOf(out);
		} finally {
			lock.readLock().unlock();
		}
	}

	public List<SignatureChange> listSignatureChanges(String repoPathFilter) {
		String normFilter = normalizeOptionalRepo(repoPathFilter);
		lock.readLock().lock();
		try {
			List<SignatureChange> out = new ArrayList<>();
			for (Map.Entry<RepoAgentKey, List<SignatureChange>> entry : signatureChangesByAgent.entrySet()) {
				if (normFilter == null || entry.getKey().repoPath().equals(normFilter)) {
					out.addAll(entry.getValue());
				}
			}
			return List.copyOf(out);
		} finally {
			lock.readLock().unlock();
		}
	}

	public List<DependencyEdge> listDependencyEdges(String repoPathFilter) {
		String normFilter = normalizeOptionalRepo(repoPathFilter);
		lock.readLock().lock();
		try {
			List<DependencyEdge> out = new ArrayList<>();
			for (Map.Entry<RepoAgentKey, List<DependencyEdge>> entry : dependencyEdgesByAgent.entrySet()) {
				if (normFilter == null || entry.getKey().repoPath().equals(normFilter)) {
					out.addAll(entry.getValue());
				}
			}
			return List.copyOf(out);
		} finally {
			lock.readLock().unlock();
		}
	}

	public SymbolGraphSnapshot snapshotGraph(String repoPathFilter, SymbolExtractorRegistry extractorRegistry) {
		long hits = extractorRegistry != null ? extractorRegistry.cacheHits() : 0L;
		long misses = extractorRegistry != null ? extractorRegistry.cacheMisses() : 0L;
		return new SymbolGraphSnapshot(
				listSymbolLeases(repoPathFilter),
				listSignatureChanges(repoPathFilter),
				listDependencyEdges(repoPathFilter),
				hits,
				misses
		);
	}

	@EventListener
	public void onAgentDeleting(AgentDeletingEvent event) {
		purgeAgent(event.agentId());
	}

	@EventListener
	public void onAgentDeleted(AgentDeletedEvent event) {
		purgeAgent(event.agentId());
	}

	public void purgeAgent(String agentId) {
		if (agentId == null || agentId.isBlank()) {
			return;
		}
		lock.writeLock().lock();
		try {
			List<FileKey> emptyFiles = new ArrayList<>();
			for (Map.Entry<FileKey, List<SymbolLeaseRecord>> entry : leasesByFile.entrySet()) {
				List<SymbolLeaseRecord> remaining = entry.getValue().stream()
						.filter(lease -> !lease.agentId().equals(agentId))
						.toList();
				if (remaining.isEmpty()) {
					emptyFiles.add(entry.getKey());
				} else if (remaining.size() != entry.getValue().size()) {
					entry.setValue(new ArrayList<>(remaining));
				}
			}
			for (FileKey empty : emptyFiles) {
				leasesByFile.remove(empty);
			}
			signatureChangesByAgent.keySet().removeIf(k -> k.agentId().equals(agentId));
			dependencyEdgesByAgent.keySet().removeIf(k -> k.agentId().equals(agentId));
			diffSnippetsByAgentFile.keySet().removeIf(k -> k.agentId().equals(agentId));
			jdbcTemplate.update("DELETE FROM symbol_leases WHERE agent_id = ?", agentId);
			jdbcTemplate.update("DELETE FROM signature_changes WHERE agent_id = ?", agentId);
			jdbcTemplate.update("DELETE FROM dependency_edges WHERE caller_agent_id = ?", agentId);
		} finally {
			lock.writeLock().unlock();
		}
	}

	private void removeAgentFileLeasesInternal(String agentId, FileKey fileKey) {
		List<SymbolLeaseRecord> existing = leasesByFile.get(fileKey);
		if (existing != null) {
			List<SymbolLeaseRecord> remaining = existing.stream()
					.filter(lease -> !lease.agentId().equals(agentId))
					.toList();
			if (remaining.isEmpty()) {
				leasesByFile.remove(fileKey);
			} else {
				leasesByFile.put(fileKey, new ArrayList<>(remaining));
			}
		}
		if (LeaseRegistry.isCaseInsensitivePath(fileKey.repoPath())) {
			jdbcTemplate.update(
					"DELETE FROM symbol_leases WHERE agent_id = ? AND repo_path = ? AND LOWER(file_path) = ?",
					agentId,
					fileKey.repoPath(),
					fileKey.filePath().toLowerCase(java.util.Locale.ROOT)
			);
		} else {
			jdbcTemplate.update(
					"DELETE FROM symbol_leases WHERE agent_id = ? AND repo_path = ? AND file_path = ?",
					agentId,
					fileKey.repoPath(),
					fileKey.filePath()
			);
		}
	}

	private static String normalizeOptionalRepo(String repoPathFilter) {
		if (repoPathFilter == null || repoPathFilter.isBlank()) {
			return null;
		}
		return LeaseRegistry.normalizeRepoPath(repoPathFilter);
	}

	private static SymbolLeaseRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
		return new SymbolLeaseRecord(
				rs.getString("symbol_lease_id"),
				rs.getString("agent_id"),
				rs.getString("repo_path"),
				rs.getString("file_path"),
				rs.getString("symbol_name"),
				rs.getString("symbol_kind"),
				rs.getString("signature"),
				rs.getInt("param_count"),
				rs.getInt("start_line"),
				rs.getInt("end_line"),
				rs.getString("updated_at")
		);
	}

	private record FileKey(String repoPath, String filePath) {
	}

	private record RepoAgentKey(String repoPath, String agentId) {
	}

	private record AgentFileKey(String agentId, FileKey fileKey) {
	}

}
