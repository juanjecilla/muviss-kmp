require "minitest/autorun"
require "stringio"
require "time"
require_relative "../replaced_runs"

# The pure rule: which runs were replaced before they started, the comment that records one, and how a later run
# tells it was already posted. No network: the Cli tests use a fake gh keyed by its arguments.
class ReplacedRunsRuleTest < Minitest::Test
  NOW = Time.utc(2026, 12, 6, 10, 0, 0)

  def rr(id, conclusion: "cancelled", started: false, age: 3600, workflow: "release-promote.yml", event: "schedule",
         title: ReplacedRuns::TITLE_SCHEDULED, promote_skipped: false)
    ReplacedRuns::Run.new(id: id, workflow: workflow, conclusion: conclusion, created_at: NOW - age,
                          url: "https://github.com/o/r/actions/runs/#{id}", started: started, event: event, title: title,
                          promote_skipped: promote_skipped)
  end

  # #1339 review: only a run that would have acted is a missed production step. The mode comes from the event and,
  # for a release-promote dispatch, from the title its run-name gives it (the runs API returns no inputs).
  def test_a_cancelled_rehearsal_dispatch_is_not_a_missed_production_step
    run = rr(1, event: "workflow_dispatch", title: ReplacedRuns::TITLE_REHEARSAL)
    assert_empty ReplacedRuns.replaced([run], current_id: 99, now: NOW)
  end

  def test_a_cancelled_dry_run_dispatch_is_not_a_missed_production_step
    run = rr(1, event: "workflow_dispatch", title: ReplacedRuns::TITLE_DRY_RUN)
    assert_empty ReplacedRuns.replaced([run], current_id: 99, now: NOW)
  end

  def test_a_cancelled_acting_dispatch_is_replaced
    run = rr(1, event: "workflow_dispatch", title: ReplacedRuns::TITLE_DISPATCH)
    assert_equal [1], ReplacedRuns.replaced([run], current_id: 99, now: NOW).map(&:id)
  end

  def test_a_cancelled_scheduled_sunday_step_is_replaced
    assert_equal [1], ReplacedRuns.replaced([rr(1)], current_id: 99, now: NOW).map(&:id)
  end

  def test_a_dispatch_with_no_mode_in_its_title_is_not_reported
    # A run from before the run-name: its inputs are unknown, so it is not called a missed production step.
    run = rr(1, event: "workflow_dispatch", title: "Release promote")
    assert_empty ReplacedRuns.replaced([run], current_id: 99, now: NOW)
  end

  def test_the_ramp_counts_on_both_events_whatever_its_title
    runs = [rr(1, workflow: "play-rollout-ramp.yml", title: "Play rollout ramp"),
            rr(2, workflow: "play-rollout-ramp.yml", event: "workflow_dispatch", title: "Play rollout ramp")]
    assert_equal [1, 2], ReplacedRuns.replaced(runs, current_id: 99, now: NOW).map(&:id)
  end

  def test_a_run_from_another_event_is_not_reported
    assert_empty ReplacedRuns.replaced([rr(1, event: "push")], current_id: 99, now: NOW)
    assert_empty ReplacedRuns.replaced([rr(2, workflow: "play-rollout-ramp.yml", event: "repository_dispatch")], current_id: 99, now: NOW)
  end

  def test_a_run_whose_promote_job_was_skipped_is_not_reported_even_with_an_acting_title
    run = rr(1, event: "workflow_dispatch", title: ReplacedRuns::TITLE_DISPATCH, promote_skipped: true)
    assert_empty ReplacedRuns.replaced([run], current_id: 99, now: NOW)
  end

  def test_a_run_cancelled_before_any_job_started_is_replaced
    assert_equal [1], ReplacedRuns.replaced([rr(1)], current_id: 99, now: NOW).map(&:id)
  end

  def test_a_run_that_started_and_was_cancelled_is_not_replaced
    assert_empty ReplacedRuns.replaced([rr(1, started: true)], current_id: 99, now: NOW)
  end

  def test_a_run_that_succeeded_or_failed_is_not_replaced
    assert_empty ReplacedRuns.replaced([rr(1, conclusion: "success"), rr(2, conclusion: "failure")], current_id: 99, now: NOW)
  end

  def test_the_running_run_itself_is_never_reported
    assert_empty ReplacedRuns.replaced([rr(7)], current_id: 7, now: NOW)
  end

  def test_a_run_older_than_the_window_is_not_reported_again
    old = ReplacedRuns::WINDOW + 1
    assert_empty ReplacedRuns.replaced([rr(1, age: old)], current_id: 99, now: NOW)
  end

  def test_a_run_at_the_edge_of_the_window_is_reported
    assert_equal [1], ReplacedRuns.replaced([rr(1, age: ReplacedRuns::WINDOW)], current_id: 99, now: NOW).map(&:id)
  end

  def test_a_run_created_after_now_is_not_reported
    future = rr(1, age: -60)
    assert_empty ReplacedRuns.replaced([future], current_id: 99, now: NOW)
  end

  def test_the_notice_names_the_run_its_link_and_carries_the_marker_first
    body = ReplacedRuns.notice(rr(42, workflow: "play-rollout-ramp.yml"))
    assert body.start_with?(ReplacedRuns.marker(42)), "the marker leads, so a later run finds it"
    assert_includes body, "play-rollout-ramp.yml run [#42](https://github.com/o/r/actions/runs/42)"
    assert_includes body, "Nothing is dispatched automatically"
  end

  def test_a_replaced_run_already_recorded_on_the_issue_is_not_posted_again
    posted = ReplacedRuns.notice(rr(1))
    assert_equal [rr(2)].map(&:id), ReplacedRuns.pending([rr(1), rr(2)], [posted, "unrelated"]).map(&:id)
  end

  def test_no_bodies_means_every_replaced_run_is_pending
    assert_equal [1, 2], ReplacedRuns.pending([rr(1), rr(2)], []).map(&:id)
  end
end

# The Cli reads both production workflows and posts on open release issues. Every gh call is answered by a fake
# keyed by its path, so the test shows exactly which calls were made and what was posted where.
class ReplacedRunsCliTest < Minitest::Test
  REPO = "owner/repo".freeze
  NOW = Time.utc(2026, 12, 6, 10, 0, 0)
  CURRENT = 500

  # Runs as the API returns them (workflow_runs), per workflow. `started` lists run ids with one job that ran;
  # `jobs` maps a run id to its jobs as the API returns them ({started_at, conclusion}). `calls` records every call.
  def fake_gh(runs: {}, started: [], jobs: {}, issues: [], comments: {}, fail: nil, comment_code: 0, calls: [])
    posts = []
    gh = lambda do |*args|
      calls << args
      return [fail, 1] if fail && args.any? { |a| a.to_s.include?(fail) }

      case args
      in ["api", "--paginate", %r{\Arepos/owner/repo/actions/workflows/([\w.-]+)/runs}, *] then
        wf = args[2][%r{workflows/([\w.-]+)/runs}, 1]
        [runs.fetch(wf, []).map { |r| JSON.generate(r) }.join("\n"), 0]
      in ["api", "--paginate", %r{\Arepos/owner/repo/actions/runs/(\d+)/jobs}, *] then
        id = args[2][%r{runs/(\d+)/jobs}, 1].to_i
        list = jobs.fetch(id) { started.include?(id) ? [{ "started_at" => NOW.iso8601, "conclusion" => "success" }] : [] }
        # The `--jq` projection of Cli#jobs, applied to each raw job: a field it does not name never reaches the adapter.
        fields = args.last[/\{([\w,]+)\}/, 1]&.split(",")
        [list.map { |j| JSON.generate(fields ? j.slice(*fields) : j) }.join("\n"), 0]
      in ["api", "--paginate", %r{\Arepos/owner/repo/issues\?}, *] then
        [issues.map { |i| JSON.generate(i) }.join("\n"), 0]
      in ["api", "--paginate", %r{\Arepos/owner/repo/issues/(\d+)/comments}, *] then
        number = args[2][%r{issues/(\d+)/comments}, 1].to_i
        [(comments[number] || []).map { |b| JSON.generate(b) }.join("\n"), 0]
      in ["issue", "comment", number, "-R", REPO, "--body", body] then
        posts << [number.to_i, body]
        ["", comment_code]
      end
    end
    [gh, posts]
  end

  def run_cli(gh, current: CURRENT)
    out = StringIO.new
    err = StringIO.new
    code = ReplacedRuns::Cli.run(repo: REPO, current_id: current, now: NOW, gh: gh, out: out, err: err)
    [code, out.string, err.string]
  end

  def cancelled(id, at = NOW - 600, event: "schedule", title: ReplacedRuns::TITLE_SCHEDULED)
    { "id" => id, "conclusion" => "cancelled", "created_at" => at.iso8601, "html_url" => "https://x/#{id}",
      "event" => event, "display_title" => title }
  end

  # #1339 review: a rehearsal or dry-run dispatch is judged from the listing, so its jobs are never read.
  def test_a_cancelled_rehearsal_or_dry_run_is_not_posted_and_its_jobs_are_not_read
    calls = []
    rehearsal = cancelled(20, event: "workflow_dispatch", title: ReplacedRuns::TITLE_REHEARSAL)
    dry = cancelled(21, event: "workflow_dispatch", title: ReplacedRuns::TITLE_DRY_RUN)
    gh, posts = fake_gh(runs: { "release-promote.yml" => [rehearsal, dry] }, issues: [release(1)], calls: calls)
    run_cli(gh)
    assert_empty posts
    assert calls.none? { |args| args[2].to_s.match?(%r{runs/2[01]/jobs}) }
  end

  # A rehearsal's jobs as GitHub lists them: `promote` skipped (with a start time, as observed live on a scheduled
  # run's skipped `rehearse`), `rehearse` cancelled while it waited on release-rehearsal.
  def test_a_run_whose_promote_job_is_skipped_is_not_posted
    jobs = [{ "name" => "promote", "started_at" => (NOW - 590).iso8601, "conclusion" => "skipped" },
            { "name" => "rehearse", "started_at" => nil, "conclusion" => "cancelled" }]
    run = cancelled(22, event: "workflow_dispatch", title: ReplacedRuns::TITLE_DISPATCH)
    gh, posts = fake_gh(runs: { "release-promote.yml" => [run] }, jobs: { 22 => jobs }, issues: [release(1)])
    run_cli(gh)
    assert_empty posts
  end

  def test_a_cancelled_acting_dispatch_is_posted
    run = cancelled(23, event: "workflow_dispatch", title: ReplacedRuns::TITLE_DISPATCH)
    gh, posts = fake_gh(runs: { "release-promote.yml" => [run] }, issues: [release(1)])
    run_cli(gh)
    assert_equal [1], posts.map(&:first)
  end

  def release(number, title = "Release 1.4.0")
    { "number" => number, "title" => title }
  end

  def test_a_replaced_run_is_posted_once_on_every_open_release_issue
    gh, posts = fake_gh(runs: { "release-promote.yml" => [cancelled(10)] }, issues: [release(1), release(2, "Release 1.5.0")])
    code, out, err = run_cli(gh)
    assert_equal 0, code, err
    assert_equal [1, 2], posts.map(&:first)
    assert posts.all? { |_, body| body.include?(ReplacedRuns.marker(10)) }
    assert_includes out, "recorded release-promote.yml run 10 on the release issue #1"
  end

  def test_a_run_already_recorded_on_an_issue_is_not_posted_again
    already = ReplacedRuns.notice(ReplacedRuns::Run.new(id: 10, workflow: "w", url: "u"))
    gh, posts = fake_gh(runs: { "release-promote.yml" => [cancelled(10)] }, issues: [release(1)], comments: { 1 => [already] })
    code, _out, _err = run_cli(gh)
    assert_equal 0, code
    assert_empty posts
  end

  def test_a_run_that_started_is_not_recorded
    gh, posts = fake_gh(runs: { "play-rollout-ramp.yml" => [cancelled(11)] }, started: [11], issues: [release(1)])
    run_cli(gh)
    assert_empty posts
  end

  # #1339 review: a production run with no rehearsal skips its `rehearse` job, and GitHub may stamp that skipped job
  # with started_at. It never ran, so a run cancelled while `promote` waited is still replaced.
  def test_a_skipped_job_with_a_start_time_does_not_count_as_started
    skipped = { "started_at" => (NOW - 590).iso8601, "conclusion" => "skipped" }
    gh, posts = fake_gh(runs: { "release-promote.yml" => [cancelled(13)] }, jobs: { 13 => [skipped] }, issues: [release(1)])
    run_cli(gh)
    assert_equal [1], posts.map(&:first)
  end

  def test_a_job_that_ran_beside_a_skipped_one_still_counts_as_started
    skipped = { "started_at" => (NOW - 590).iso8601, "conclusion" => "skipped" }
    ran = { "started_at" => (NOW - 580).iso8601, "conclusion" => "cancelled" }
    gh, posts = fake_gh(runs: { "release-promote.yml" => [cancelled(14)] }, jobs: { 14 => [skipped, ran] }, issues: [release(1)])
    run_cli(gh)
    assert_empty posts
  end

  # #1339 review: a cancelled run outside the window is not asked for its jobs at all (one call per old run, and a
  # failed one would stop the recent notices). The edge of the window is still inside.
  def test_a_cancelled_run_outside_the_window_is_not_asked_for_its_jobs
    calls = []
    old = cancelled(15, NOW - ReplacedRuns::WINDOW - 1)
    edge = cancelled(16, NOW - ReplacedRuns::WINDOW)
    gh, posts = fake_gh(runs: { "release-promote.yml" => [old, edge] }, issues: [release(1)], fail: "runs/15/jobs", calls: calls)
    code, _out, err = run_cli(gh)
    assert_equal 0, code
    refute_includes err, "::warning::"
    assert calls.none? { |args| args[2].to_s.include?("runs/15/jobs") }, "an old run's jobs are not read"
    assert calls.any? { |args| args[2].to_s.include?("runs/16/jobs") }, "a run at the edge is read"
    assert_equal [1], posts.map(&:first)
    assert posts.first.last.include?(ReplacedRuns.marker(16))
  end

  def test_both_production_workflows_are_read
    gh, posts = fake_gh(runs: { "release-promote.yml" => [], "play-rollout-ramp.yml" => [cancelled(12)] }, issues: [release(1)])
    run_cli(gh)
    assert_equal [1], posts.map(&:first)
    assert_includes posts.first.last, "play-rollout-ramp.yml run [#12]"
  end

  def test_no_open_release_issue_is_a_warning_and_exit_zero
    gh, posts = fake_gh(runs: { "release-promote.yml" => [cancelled(10)] }, issues: [])
    code, _out, err = run_cli(gh)
    assert_equal 0, code, "a record never holds a release"
    assert_includes err, "::warning::"
    assert_empty posts
  end

  def test_an_unreadable_listing_is_a_warning_and_posts_nothing
    gh, posts = fake_gh(runs: { "release-promote.yml" => [cancelled(10)] }, issues: [release(1)], fail: "workflows/release-promote.yml")
    code, _out, err = run_cli(gh)
    assert_equal 0, code
    assert_includes err, "::warning::"
    assert_empty posts
  end

  def test_a_failed_comment_is_a_warning_not_a_silent_pass
    gh, _posts = fake_gh(runs: { "release-promote.yml" => [cancelled(10)] }, issues: [release(1)], comment_code: 1)
    code, _out, err = run_cli(gh)
    assert_equal 0, code
    assert_includes err, "posting on the release issue #1"
  end

  def test_the_running_run_is_not_recorded_against_itself
    gh, posts = fake_gh(runs: { "release-promote.yml" => [cancelled(CURRENT)] }, issues: [release(1)])
    run_cli(gh)
    assert_empty posts
  end

  def test_a_malformed_repository_is_refused_before_any_call
    called = false
    gh = ->(*) { called = true; ["", 0] }
    err = StringIO.new
    code = ReplacedRuns::Cli.run(repo: "not a repo", current_id: 1, now: NOW, gh: gh, out: StringIO.new, err: err)
    assert_equal 0, code, "a record never holds a release"
    assert_includes err.string, "::warning::"
    refute called
  end

  # CodeRabbit round 3 (#1518): release.yml's promote job waits in the play-promote group after its tag job ran.
  def merge_run(id, promote_started:, conclusion: "cancelled")
    ReplacedRuns::Run.new(id: id, workflow: "release.yml", conclusion: conclusion, created_at: NOW - 3600,
                          url: "https://github.com/o/r/actions/runs/#{id}", started: true, event: "pull_request",
                          title: "Release 1.7.1", promote_skipped: false, promote_started: promote_started)
  end

  def test_a_merge_whose_promote_job_was_replaced_after_its_tag_job_ran_is_reported
    assert_equal [1], ReplacedRuns.replaced([merge_run(1, promote_started: false)], current_id: 99, now: NOW).map(&:id)
  end

  def test_a_merge_whose_promote_job_started_is_not_reported_as_replaced
    assert_empty ReplacedRuns.replaced([merge_run(1, promote_started: true)], current_id: 99, now: NOW)
  end

  def test_a_merge_whose_promote_job_was_skipped_is_not_reported
    run = merge_run(1, promote_started: false)
    run.promote_skipped = true
    assert_empty ReplacedRuns.replaced([run], current_id: 99, now: NOW)
  end

  def test_the_notice_for_a_merge_says_to_rerun_the_promotion_not_dispatch_it
    text = ReplacedRuns.notice(merge_run(7, promote_started: false))
    # A rerun of the promotion alone would reuse the old approval, which release.yml refuses (#1983).
    assert_includes text, "re-running the `approve-production` job of that run"
    refute_includes text, "--failed"
    assert_includes text, "before its production step began"
  end

  # CodeRabbit round 4 (#1518): the Jobs API gives a job a started_at even when it was cancelled while queued. The
  # fixtures are real payloads from this repository's Actions API (a queued-cancelled job, and one cancelled after
  # its runner took it); only the name is changed to `promote`, the one field the rule reads for the job's role.
  FIXTURES = File.expand_path("fixtures", __dir__)

  def real_job(file, name: "promote")
    JSON.parse(File.read(File.join(FIXTURES, file))).merge("name" => name)
  end

  # The Jobs API reply goes through the `--jq` projection in `Cli#jobs`, which must keep runner_id: release.yml's
  # verdict turns on it (CodeRabbit round 8, #1518). The fake applies that projection to the real payloads, so a
  # projection that drops a field fails these tests and not a live run.
  def release_run(id)
    cancelled(id, event: "pull_request", title: "Merge pull request #1515")
  end

  def test_the_jobs_projection_asks_for_runner_id
    calls = []
    gh, _posts = fake_gh(runs: { "release.yml" => [release_run(30)] }, jobs: { 30 => [real_job("job_cancelled_while_queued.json")] }, issues: [release(1)], calls: calls)
    run_cli(gh)
    jq = calls.find { |args| args[2].to_s.include?("runs/30/jobs") }.last
    assert_includes jq, "runner_id"
  end

  def test_a_release_promote_cancelled_while_queued_is_replaced_through_the_projection
    gh, posts = fake_gh(runs: { "release.yml" => [release_run(31)] }, jobs: { 31 => [real_job("job_cancelled_while_queued.json")] }, issues: [release(1)])
    run_cli(gh)
    assert_equal 1, posts.size, "queued: its promote never reached a runner, so the release was not replaced"
  end

  def test_a_release_promote_cancelled_after_its_runner_took_it_is_not_replaced_through_the_projection
    gh, posts = fake_gh(runs: { "release.yml" => [release_run(32)] }, jobs: { 32 => [real_job("job_cancelled_after_start.json")] }, issues: [release(1)])
    run_cli(gh)
    assert_empty posts, "its runner took the promote job, so it began and is not replaced"
  end

  # The approval is a job of its own (#1983): a run cancelled while it waits for it has a cancelled approval and a
  # skipped promote. The promotion was due and did not happen, so it is still reported.
  def test_a_merge_cancelled_while_it_waited_for_approval_is_reported
    waiting = [real_job("job_cancelled_while_queued.json", name: "approve-production"),
               { "name" => "promote", "conclusion" => "skipped", "started_at" => "2026-10-01T00:00:00Z", "runner_id" => nil }]
    gh, posts = fake_gh(runs: { "release.yml" => [release_run(33)] }, jobs: { 33 => waiting }, issues: [release(1)])
    run_cli(gh)
    assert_equal 1, posts.size
  end

  # An auto-release merge skips both: the Sunday step promotes it.
  def test_a_merge_that_skips_the_approval_and_the_promotion_is_not_reported
    skipped = %w[approve-production promote].map do |name|
      { "name" => name, "conclusion" => "skipped", "started_at" => "2026-10-01T00:00:00Z", "runner_id" => nil }
    end
    gh, posts = fake_gh(runs: { "release.yml" => [release_run(34)] }, jobs: { 34 => skipped }, issues: [release(1)])
    run_cli(gh)
    assert_empty posts
  end

  def test_the_real_queued_cancelled_job_carries_a_started_at_but_did_not_begin
    job = real_job("job_cancelled_while_queued.json")
    refute_nil job["started_at"], "the API gives it a started_at (the premise of the finding)"
    assert_nil job["runner_id"]
    refute ReplacedRuns::Cli.promote_began?(job)
  end

  def test_a_real_promote_job_cancelled_after_its_runner_took_it_began
    assert ReplacedRuns::Cli.promote_began?(real_job("job_cancelled_after_start.json"))
  end

  def test_a_queued_cancelled_promote_is_reported_as_replaced
    job = real_job("job_cancelled_while_queued.json")
    run = merge_run(1, promote_started: ReplacedRuns::Cli.promote_began?(job))
    assert_equal [1], ReplacedRuns.replaced([run], current_id: 99, now: NOW).map(&:id)
  end

  def test_a_skipped_promote_job_did_not_begin_even_with_a_runner
    job = real_job("job_cancelled_after_start.json").merge("conclusion" => "skipped")
    refute ReplacedRuns::Cli.promote_began?(job)
  end

  def test_started_job_for_the_production_workflows_is_unchanged
    queued = real_job("job_cancelled_while_queued.json", name: "rehearse")
    assert ReplacedRuns::Cli.started_job?(queued), "release-promote and the ramp keep the timestamp rule"
  end
end
