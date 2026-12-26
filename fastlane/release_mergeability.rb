# The nightly check that every live release branch still merges into main (#713).
#
# The Sunday step is the first time a release branch meets main's merge, a week
# after the conflict was made. This runs every night, for every version that is
# still in internal or beta, in version order. Each branch is merged onto the
# base the versions before it leave behind (their merges, built in memory and
# never pushed), so a version is judged as the Sunday step will judge it.
#
#   - a branch that merges cleanly, or whose only conflicts the promotion
#     resolves itself (ReleaseMerge::ALLOWED_CONFLICTS), is clean: any blocker
#     raised for that version is closed and its release-blocker label removed;
#   - any other conflict raises one "Release X.Y.Z does not merge into main"
#     issue with release-blocker, in the version's milestone (which holds the
#     Sunday step), and a single comment on "Release X.Y.Z" naming the paths;
#   - a branch whose only conflicts with main are ones the sync rules resolve (docs/adr amendments, release notes,
#     changelog; ReleaseMerge::SYNC_*) is :sync: the nightly pushes main's merge into it to sync/main-into-release-X
#     and opens the PR into release/X. That PR is the one thing this check writes, and the approver recomputes
#     the merge before it is approved (#c). The version keeps its blocker until the check finds the release merging,
#     so a sync PR a person closes unmerged does not release the Sunday step (#1748). A sync branch holding
#     anything but an earlier nightly merge is left alone and blocks for a person.
#   - the run exits non-zero while any version is blocked, so it fails visibly.
#
# Nothing is pushed and no ref moves: the merges exist only as objects.
#
#   ruby fastlane/release_mergeability.rb        GH_REPO and GH_TOKEN set (release-train.yml)
require "json"
require "stringio"
require_relative "release_merge"
require_relative "release_stages"

module ReleaseMergeability
  BLOCKER_LABEL = "release-blocker".freeze
  # commit is set only for :sync, the nightly's merge of main into release/X, pushed to its sync branch. chain is the
  # merge the next version is judged onto: the same sync carried over the chain base it was checked against (review on
  # #1577). The published commit stays on its own release and main.
  # held: a :sync that is not published because it depends on another (a dependent sync). The verdict stays :sync so the chain
  # still carries; failed? and the summary read held.
  Result = Struct.new(:version, :verdict, :paths, :reason, :commit, :chain, :held)

  def self.blocker_title(version)
    "Release #{version} does not merge into main"
  end

  # Hidden in the comment so a rerun can find it. It names the paths, so a
  # different conflict is a new comment, and the same one is not repeated.
  def self.marker(paths)
    "<!-- release-mergeability: #{paths.sort.join(', ')} -->"
  end

  # Hidden in a blocker a sync raised. Such a hold outlives its PR: a person can close the PR unmerged, and the version
  # then stays held until main alone merges with it (owner decision, 2026-12-25).
  SYNC_HOLD = "<!-- release-mergeability: sync hold -->".freeze

  # The one judge of a nightly sync merge (#1577). The commit is the nightly's own merge when it has two parents, the
  # first the release head or an earlier one, the second main or an earlier main, and its tree is exactly the merge
  # verify_sync recomputes from those parents. The nightly checker and the forward workflow both ask this, so the
  # parent rule and the tree check have one definition. Any exception is for the caller to treat as "not its own".
  def self.own_sync?(git, sha, release_head:, main:)
    parents = git.parents_of(sha)
    return false unless parents.size == 2
    return false unless git.ancestor?(parents[0], release_head) && git.ancestor?(parents[1], main)

    git.verify_sync(sha, release: parents[0], main: parents[1]).nil?
  end

  class Checker
    def initialize(git:, issues:, out: $stdout)
      @git = git
      @issues = issues
      @out = out
      # version => the blocker this run raised, as { "number", "body" }.
      @raised = {}
    end

    # One Result per live version whose branch exists, in the order judged.
    def run
      base = @git.main_sha
      @main = base
      carried_sync = false
      live_versions.each_with_object([]) do |version, results|
        head = @git.rev_parse("origin/release/#{version}")
        next unless head

        judged, next_base = judge(version, base, head)
        # Clean only on a chain that carries a sync not yet on main: the clean result depends on a repair that may never
        # land, so it is a hold. A release that is clean against main too is independent and clears (review on #1577).
        if carried_sync && %i[clean allowed].include?(judged.verdict)
          on_main = judge(version, @main, head).first
          unless %i[clean allowed].include?(on_main.verdict)
            detail = on_main.reason || "conflicts in #{on_main.paths.join(', ')}"
            judged = Result.new(version, :blocked, on_main.paths,
                                "clean only on a chain that carries a sync not yet on main; against main: #{detail}")
            next_base = base
          end
        end
        result = begin
          apply(judged, head: head, dependent: carried_sync && judged.verdict == :sync)
        rescue StandardError
          # Contained per release: the run goes on with the later versions and fails visibly. Nothing is cleared (review on #1577).
          Result.new(version, :unknown, judged.paths, "could not be published this run; the next run judges it again")
        end
        # The chain moves only for a verdict that was acted on: a sync refused at publication leaves the base where it was
        # (review on #1577).
        base = next_base if %i[clean allowed sync].include?(result.verdict)
        # Only a sync that is in the chain makes a later verdict dependent on an unlanded repair. An ordinary clean
        # predecessor does not (review on #1577, round 6).
        carried_sync ||= result.verdict == :sync
        @out.puts line(result)
        results << result
      end
    end

    def failed?(results)
      results.any? { |r| %i[blocked unknown].include?(r.verdict) || r.held }
    end

    private

    # [Result, the base the next version is judged on]. A version that cannot
    # merge leaves the base where it was, so the ones after it are judged on
    # the last merge that could be built, and say so in their reason.
    def judge(version, base, head)
      merged = @git.merge_commit(base, head, message: "Merge release/#{version} into main (nightly check, not pushed)")
      if merged[:commit].nil?
        sync = sync_result(version, head, base)
        return [sync, sync.chain] if sync

        reason = merged[:reason] || "conflicts in #{merged[:conflicts].join(', ')}"
        [Result.new(version, :blocked, merged[:conflicts], reason), base]
      else
        verdict = merged[:conflicts].empty? ? :clean : :allowed
        [Result.new(version, verdict, merged[:conflicts], nil), merged[:commit]]
      end
    rescue ReleaseMerge::Unresolvable => e
      [Result.new(version, :blocked, ["CHANGELOG.md"], e.message), base]
    rescue StandardError
      # A check that failed is not a clean one: the release is held until a run checks it (review on #1577).
      [Result.new(version, :blocked, [], "could not be checked this run; held until the next run checks it"), base]
    end

    # The sync (#c): when the conflicts resolve by the sync rules against the real main, the release branch takes
    # main by a merge the nightly builds and the approver recomputes. nil when a person must judge it.
    # Only a conflict with main itself is a sync. When release/X merges cleanly into main and only collides with an
    # earlier version in the chain, main is not the cause, and a sync would not clear it: that stays blocked.
    # Once an earlier release is merged into the base, the sync must also merge onto that base, under the sync rules:
    # a collision with a predecessor is not main's doing, and a sync built on main alone would leave it in place. The
    # check is sync_merge, not merge_commit: an ADR-only conflict with an earlier sync resolves by the ADR union there,
    # and merge_commit would refuse it (review on #1577).
    def sync_result(version, head, base)
      built = @git.sync_merge(head, @main, message: "Merge main into release/#{version} (sync, nightly)")
      return nil if built[:commit].nil? || built[:conflicts].empty?
      chain = base == @main ? built[:commit] : @git.sync_merge(base, built[:commit], message: "sync onto the chain")[:commit]
      return nil unless chain

      Result.new(version, :sync, built[:conflicts], nil, built[:commit], chain)
    end

    # The result that was acted on: a sync that cannot be pushed becomes a blocker, and is reported as one.
    # dependent: the sync was built on a chain that carries a sync not yet on main, so it never clears a hold here; the
    # hold stays until that predecessor lands (review on #1577).
    # head: the release head the verdict was judged on.
    def apply(result, head:, dependent: false)
      case result.verdict
      when :blocked
        raise_blocker(result)
        result
      when :clean, :allowed
        waiting = close_stale_sync(result, head)
        return waiting if waiting

        clear_blocker(result.version)
        result
      when :sync then publish_sync(result, dependent: dependent)
      # Unknown is reported and the run fails, but it clears nothing and raises no blocker: the check could not judge it.
      when :unknown then result
      end
    end

    # A sync PR left from an earlier conflict is stale once the release merges into main again. It would hold promotion as
    # a fix in flight, so it is closed first. If it cannot be closed the blocker stays (review on #1577).
    # Stale means clean against main itself: a release that is clean only on top of an earlier one still conflicts with
    # main, so its PR is left open (#1876) and the blocker stays, also once a person closes that PR unmerged. It clears
    # when main alone merges with the release, or when a person removes the label: then there is no blocker to keep
    # (owner decision, 2026-12-25). The verdict stays clean, so the chain still carries it.
    # Returns nil when nothing is left to hold, else the result to report. A PR or a head that is no longer the one judged is held for a person (#1878).
    def close_stale_sync(result, head)
      pr = @issues.sync_pr(result.version)
      return nil unless pr || sync_hold?(result.version)

      on_main = judge(result.version, @main, head).first
      unless %i[clean allowed].include?(on_main.verdict)
        @out.puts "release #{result.version}: #{pr ? 'its sync PR stays open and it' : 'its sync PR was closed unmerged; it'} stays held, main alone does not merge with it yet"
        raise_blocker(Result.new(result.version, :blocked, on_main.paths,
                                 "It merges only on top of an earlier version, not with main alone. The hold stays until main merges with it (merge its sync PR, or let the earlier version ship first), or until a person removes the release-blocker label"), sync: true)
        return result
      end
      return nil unless pr

      changed = changed_since_judged(result.version, head, pr.fetch("headRefOid"))
      return cleanup_held(result, "#{changed}; its sync PR was not closed") if changed

      @issues.close_sync_pr(result.version, pr.fetch("number"))
      nil
    rescue StandardError
      cleanup_held(result, "could not close its stale sync PR; held until the next run closes it")
    end

    # The release merges, so no path is named: an allowed CHANGELOG.md conflict needs no change on the branch.
    def cleanup_held(result, reason)
      held(Result.new(result.version, result.verdict, []), reason)
    end

    # Whether the version's open blocker was raised for a sync.
    def sync_hold?(version)
      @issues.open_blocker(version)&.fetch("body").to_s.include?(SYNC_HOLD)
    end

    # What moved since the clean verdict, or nil when its sync PR may be closed. The PR's head must be the nightly's own
    # merge, so a commit someone pushed to the branch is never closed away. The heads are read last, just before the
    # close: gh has no close that names an expected head, so that last moment stays open.
    def changed_since_judged(version, head, pr_head)
      branch = "sync/main-into-release-#{version}"
      return "#{branch} holds a commit that is not the nightly's own merge; a person judges it" unless own_sync?(pr_head, head)
      return "main moved during the check" unless @git.main_sha == @main
      return "release/#{version} moved during the check" unless @git.fetched_branch_sha("release/#{version}") == head
      return "#{branch} moved during the check" unless @git.fetched_branch_sha(branch) == pr_head

      nil
    end

    # Any failure to publish a sync holds its release: the conflict with main is still there, so the release keeps its
    # blocker and the next run tries again (review on #1577).
    def publish_sync(result, dependent: false)
      apply_sync(result, dependent: dependent)
    rescue StandardError
      held(result, "could not be published this run; held until the next run publishes it")
    end

    def held(result, reason)
      blocked = Result.new(result.version, :blocked, result.paths, reason)
      raise_blocker(blocked)
      blocked
    end

    # Pushes the nightly's sync merge to its own branch and opens the PR into release/X. The branch is only moved
    # when it holds nothing but an earlier nightly merge of the same release head (verify_sync); anything a person
    # pushed there is left alone and the blocker says so. The PR, once open, follows the branch.
    # The blocker stays while the sync is only proposed: the open PR also holds promotion, but a person can close it
    # unmerged. The run that finds the release merging into main clears it (#1748).
    def apply_sync(result, dependent: false)
      branch = "sync/main-into-release-#{result.version}"
      release_branch = "release/#{result.version}"
      # A dependent sync is held before anything is pushed or opened: the predecessor's sync is not on main, so this
      # one waits for it. The verdict stays :sync so the chain still carries (review on #1577).
      if dependent
        reason = "depends on a sync not yet on main; held until that sync lands"
        raise_blocker(Result.new(result.version, :blocked, result.paths, reason))
        return result.dup.tap { |r| r.reason = reason; r.held = true }
      end
      # The merge's first parent is the release head the check read. A head that moved since is not published on it:
      # held, and the next run judges the new head (review on #1577).
      unless @git.fetched_branch_sha(release_branch) == @git.parents_of(result.commit).first
        return held(result, "#{release_branch} moved during the check; held until the next run judges it")
      end

      current = @git.fetched_branch_sha(branch)
      published = !current.nil? && same_merge?(current, result.commit)
      unless published || current.nil? || own_sync?(current, @git.rev_parse("origin/#{release_branch}"))
        return held(result, "#{branch} holds a commit that is not the nightly's own merge; a person judges it")
      end

      # Raised before the push and the PR, so no failure after this leaves the PR as the only hold.
      raise_blocker(Result.new(result.version, :blocked, result.paths,
                               "It needs main merged in: merge the sync PR from #{branch}. The hold stays until then, even if that PR is closed"), sync: true)
      unless published
        begin
          @git.push_sync(result.commit, branch, expected: current)
        rescue StandardError
          # The lease refused: another writer moved the sync branch since it was read. Nothing was changed.
          return held(result, "#{branch} moved during the check; held until the next run judges it")
        end
      end

      unless @issues.sync_pr(result.version)
        begin
          @issues.open_sync_pr(result.version, branch, sync_body(result))
        rescue StandardError
          # The branch is pushed and stays; the next run finds it as its own and opens the PR (review on #1577).
          return held(result, "#{branch} is pushed but its PR could not be opened; held until the next run opens it")
        end
      end
      # The head may have moved since the check, after the push and the PR. The sync then stands on a stale parent, so
      # the hold says so and the next run judges the new head (review on #1577).
      # The sync branch tip is checked too: a writer may have pushed to it after the push or the reuse (review on #1577).
      tip = @git.fetched_branch_sha(branch)
      unless @git.fetched_branch_sha(release_branch) == @git.parents_of(result.commit).first && tip && same_merge?(tip, result.commit)
        return held(result, "#{release_branch} or #{branch} moved after the sync was published; held until the next run judges it")
      end
      result
    end

    # The same parents and the same tree. The nightly rebuilds the merge each run and git stamps a new time on it, so
    # an identical merge has a new sha: comparing shas would push every night (review on #1577).
    def same_merge?(sha, commit)
      @git.parents_of(sha) == @git.parents_of(commit) && @git.tree_of(sha) == @git.tree_of(commit)
    end

    # Whether a sync branch's commit is the nightly's merge of its own two parents: the first is the release head or
    # one of its earlier heads, the second is main or an earlier main. A merge whose parent is a commit made on top
    # of either is a person's edit, and replacing it would drop that edit. verify_sync recomputes the merge from the
    # parents it is given, so it cannot tell a foreign parent from a real one (review on #1577).
    # An exception from verification is "not its own" (review on #1577): the sync is blocked for a person, and the
    # run continues with the later versions.
    def own_sync?(sha, release_head)
      ReleaseMergeability.own_sync?(@git, sha, release_head: release_head, main: @main)
    rescue StandardError
      false
    end

    def sync_body(result)
      <<~TEXT
        The nightly check (#c): release #{result.version} does not merge into main by itself, and its conflicts
        (#{result.paths.join(', ')}) resolve by the sync rules. This PR is that merge: the release branch takes
        main, with the release head as its first parent. The approver judges it by recomputing the merge from the
        two parents, and a person merges it. A new main moves this PR to a new merge.
      TEXT
    end

    # sync: the hold is a sync's. A blocker that was one stays one, whatever a later run writes in it.
    def raise_blocker(result, sync: false)
      # One version can be raised twice in a run (the sync's hold, then a publication failure), and open_blocker is a
      # search whose index lags the write, so the run's own blocker is remembered rather than looked up.
      existing = @raised[result.version] || @issues.open_blocker(result.version)
      body = blocker_body(result)
      body += "\n#{SYNC_HOLD}\n" if sync || existing&.fetch("body").to_s.include?(SYNC_HOLD)
      if existing
        @issues.update_blocker_body(existing["number"], body) unless existing["body"] == body
        number = existing["number"]
      else
        number = @issues.create_blocker(result.version, body)
      end
      @raised[result.version] = { "number" => number, "body" => body }
      comment_once(result)
    end

    def clear_blocker(version)
      @issues.clear_blocker(version) if @issues.open_blocker(version)
    end

    def comment_once(result)
      issue = @issues.release_issue(result.version)
      return @out.puts("no release issue for #{result.version}; nothing to comment on") unless issue

      marker = ReleaseMergeability.marker(result.paths)
      return if @issues.comments(issue["number"]).include?(marker)

      @issues.comment(issue["number"], <<~TEXT)
        #{marker}
        #{comment_reason(result)} The nightly check raised "#{ReleaseMergeability.blocker_title(result.version)}" (release-blocker). It clears that issue once release/#{result.version} merges cleanly again.
      TEXT
    end

    # A hold with no conflicting path (a check or a cleanup that did not finish) is not told as a conflict.
    def comment_reason(result)
      return "Release #{result.version} is held: #{result.reason}." if result.paths.empty?

      "Release #{result.version} no longer merges into main: #{result.paths.join(', ')} conflict."
    end

    def blocker_body(result)
      if result.paths.empty?
        return <<~TEXT
          Release #{result.version} is held by the nightly check (#713). #{result.reason}.

          The nightly closes this issue and removes release-blocker once a run finds the branch merging into main with nothing left to settle. While it is open the Sunday step holds release #{result.version}.
        TEXT
      end

      <<~TEXT
        Release #{result.version} does not merge into main. #{result.reason}.

        Conflicting paths:
        #{result.paths.map { |p| "- #{p}" }.join("\n")}

        The Sunday step can only resolve #{ReleaseMerge::ALLOWED_CONFLICTS.join(', ')} by itself, so this needs a change on release/#{result.version}: a PR into the branch, or a rebase onto main. The nightly check (#713) closes this issue and removes release-blocker once the branch merges again.

        While it is open the Sunday step holds release #{result.version}.
      TEXT
    end

    def line(result)
      case result.verdict
      when :clean then "release #{result.version}: merges into main"
      when :allowed then "release #{result.version}: merges, resolving #{result.paths.join(', ')}"
      when :sync
        return "release #{result.version}: held, #{result.reason}; publication deferred" if result.held

        "release #{result.version}: needs main merged in; sync PR opened (#{result.paths.join(', ')})"
      when :blocked then "release #{result.version}: does NOT merge: #{result.reason}"
      when :unknown then "release #{result.version}: #{result.reason}"
      end
    end

    # Live versions (internal or beta) in version order. A marker that does not
    # parse is skipped, as the promotion skips it, rather than failing the run.
    def live_versions
      @issues.release_issues.filter_map do |issue|
        state = begin
          ReleaseStages.parse(issue["body"])
        rescue JSON::ParserError
          nil
        end
        next unless state && [ReleaseStages::INTERNAL, ReleaseStages::BETA].include?(state["stage"])

        state["version"]
      end.sort_by { |version| Gem::Version.new(version) }
    end
  end

  # The real issue side, through gh. The release issues are read by the
  # promotion's own adapter, so both see the same list.
  class GitHubIssues
    def initialize(repo:, token:)
      require_relative "release_promote"
      @repo = repo
      @env = { "GH_TOKEN" => token }
      @release = ReleasePromotionAdapters::GitHub.new(repo: repo, token: token)
    end

    def release_issues
      @release.release_issues
    end

    def release_issue(version)
      release_issues.find { |issue| issue["title"] == ReleaseStages.title(version) }
    end

    def open_blocker(version)
      title = ReleaseMergeability.blocker_title(version)
      found = JSON.parse(gh("issue", "list", "--repo", @repo, "--state", "open", "--label", BLOCKER_LABEL,
                            "--search", %(in:title "#{title}"), "--json", "number,title,body"))
      found.find { |issue| issue["title"] == title }
    end

    # The new issue's URL, as gh prints it: gh takes it wherever it takes a number.
    def create_blocker(version, body)
      gh("issue", "create", "--repo", @repo, "--title", ReleaseMergeability.blocker_title(version),
         "--label", BLOCKER_LABEL, "--milestone", version, "--body-file", "-", stdin: body)
    end

    def update_blocker_body(number, body)
      gh("issue", "edit", number.to_s, "--repo", @repo, "--body-file", "-", stdin: body)
    end

    # Removes the label, then closes the issue: a closed issue is no longer one
    # the next run looks for, so a clear is not repeated either.
    def clear_blocker(version)
      number = open_blocker(version)&.fetch("number")
      return unless number

      gh("issue", "edit", number.to_s, "--repo", @repo, "--remove-label", BLOCKER_LABEL)
      gh("issue", "close", number.to_s, "--repo", @repo,
         "--comment", "#{ReleaseMergeability.blocker_title(version)} no longer applies: the branch merges into main again (nightly check, #713).")
    end

    # The bodies of an issue's comments, as one string: enough to search for a marker.
    # The open sync PR of a release line, or nil. Head and base are both pinned, so a PR some other branch opened
    # into the same release is never mistaken for this one.
    # Only the release App's own PR from this repository counts. A person's or a fork's PR with the same head and base is
    # not this sync; opening a second one then fails, and the caller holds the release (review on #1577).
    def sync_pr(version)
      found = JSON.parse(gh("pr", "list", "--repo", @repo, "--head", "sync/main-into-release-#{version}",
                            "--base", "release/#{version}", "--state", "open", "--json", "number,headRefOid,author,isCrossRepository"))
      # gh prints a bot author as app/<slug> (as back-merge.sh and dependabot-approve.yml read it), not <slug>[bot].
      login = ENV["RELEASE_APP_SLUG"].to_s.empty? ? nil : "app/#{ENV['RELEASE_APP_SLUG']}"
      found.find { |pr| login && !pr["isCrossRepository"] && pr.dig("author", "login") == login }
    end

    def close_sync_pr(version, number)
      gh("pr", "close", number.to_s, "--repo", @repo,
         "--comment", "Closed by the nightly check: release/#{version} merges into main again, so this sync is stale (#713).")
    end

    def open_sync_pr(version, branch, body)
      gh("pr", "create", "--repo", @repo, "--base", "release/#{version}", "--head", branch,
         "--title", "Merge main into release/#{version} (nightly sync)", "--body-file", "-", stdin: body)
    end

    def comments(number)
      gh("api", "--paginate", "repos/#{@repo}/issues/#{number}/comments", "--jq", ".[].body")
    end

    def comment(number, body)
      gh("issue", "comment", number.to_s, "--repo", @repo, "--body-file", "-", stdin: body)
    end

    private

    def gh(*args, stdin: nil)
      ReleasePromotionAdapters::Shell.capture("gh", *args, stdin: stdin, env: @env)
    end
  end
end

if __FILE__ == $PROGRAM_NAME
  repo = ENV.fetch("GH_REPO") { ENV.fetch("GITHUB_REPOSITORY", "") }
  checker = ReleaseMergeability::Checker.new(
    git: ReleaseMerge::Repo.new,
    issues: ReleaseMergeability::GitHubIssues.new(repo: repo, token: ENV["GH_TOKEN"].to_s),
  )
  results = checker.run
  if (summary = ENV["GITHUB_STEP_SUMMARY"])
    File.open(summary, "a") { |f| results.each { |r| f.puts "- #{r.version}: #{r.verdict}#{r.reason ? " — #{r.reason}" : ''}" } }
  end
  exit(checker.failed?(results) ? 1 : 0)
end
