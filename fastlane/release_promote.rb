# The Sunday step of the staged releases (ADR 0030): promote every version whose
# step is due, when every gate passes, and hold it (saying why on its release
# issue) when one does not. A held version is retried the next Sunday, or by a
# dispatch of release-promote.yml.
#
#   ruby fastlane/release_promote.rb run                       DRY_RUN=false acts; anything else only prints
#   ruby fastlane/release_promote.rb complete X.Y.Z            the ramp reached 100%: close the release issue
#   ruby fastlane/release_promote.rb record-production X.Y.Z   release.yml promoted it (the manual path)
#   ruby fastlane/release_promote.rb record-superseded X.Y.Z BY_VERSION   a hotfix took over X.Y.Z's staged production rollout (#1521)
#   ruby fastlane/release_promote.rb retire X.Y.Z BY_VERSION   X.Y.Z never reached production; BY_VERSION carries its changes (#1571)
#     retire reads what production carries from Play and refuses when the version's code or a later one is there,
#     and refuses while the iOS track is in production or in flight, or a release-rc.yml run of the version is
#     unfinished (#1589), and while BY_VERSION lacks a commit of the version (#1879, release_carriage.rb);
#     --accept-not-carried=SHA[,SHA] accepts the named commits. Run it from retire-release.yml, whose apply job is in the play-promote group (#1582).
#   ruby fastlane/release_promote.rb record-testflight vX.Y.Z-rcN   the iOS RC job uploaded it to TestFlight internal (#604)
#   ruby fastlane/release_promote.rb record-rc vX.Y.Z-rcN          release-rc.yml tagged the candidate: the issue's "Latest RC" (#695)
#   ruby fastlane/release_promote.rb rc-track VERSION release|hotfix   the Play track a new candidate goes to (none for a hotfix)
#   ruby fastlane/release_promote.rb record-track vX.Y.Z-rcN TRACK     the candidate reached TRACK on Play (after its upload)
#
# ReleaseGates is pure. ReleasePromotion decides and acts through four adapters
# (GitHub, git, Play, Sentry) that the tests replace with fakes; the real ones
# shell out to gh, git and fastlane and never print a token.
require "date"
require "json"
require "open3"
require "stringio"
require "tmpdir"
require_relative "release_stages"
require_relative "release_merge"
require_relative "release_carriage"
require_relative "sentry_gate"
require_relative "play_target"
require_relative "app_store_connect"

module ReleaseGates
  GREEN = %w[success skipped neutral].freeze

  # Is the commit's CI green? `runs` are check runs as {"id","name","status",
  # "conclusion"}. Judged per check name, because the same commit carries
  # duplicates: the push run, and the runs the release PR starts when the
  # Sunday step opens it. A run cancelled by concurrency says nothing (#699),
  # and a duplicate still in progress does not unsay a completed one. A name is
  # green when its newest completed, non-cancelled run is. A name with no such
  # run (only running or cancelled ones) is not: it has not finished passing.
  # Names are matched across workflows, so two jobs sharing a name would mask
  # each other; release-rc's job is `build / build`, distinct from ci's `build`.
  # No runs at all is not green: "we could not look" is not "nothing is wrong".
  def self.checks_green?(runs)
    return false if runs.empty?

    runs.group_by { |r| r["name"] }.all? do |_, same|
      done = same.select { |r| r["status"] == "completed" && r["conclusion"] != "cancelled" }
      latest = done.max_by { |r| r["id"].to_i }
      latest && GREEN.include?(latest["conclusion"])
    end
  end

  BRANCH_PREFIX = "release/".freeze

  module_function

  # The step due for a state today, or nil. Production is a full week after the
  # beta that actually happened, so a held beta step moves production with it.
  def due_step(state, today)
    case state["stage"]
    when ReleaseStages::INTERNAL
      beta = ReleaseStages.marker_date(state["beta_on"])
      beta && today >= beta ? :beta : nil
    when ReleaseStages::BETA
      # An iOS-only override merged this version without Play (ADR 0033): Play
      # waits for the owner, so nothing here may promote it.
      return nil if state["ios_override_on"] && state["merged_on"]
      # Merged into main, but the Play promotion after it failed: retry only
      # the promotion, never the merge.
      return :play_retry if state["merged_on"]

      done = ReleaseStages.marker_date(state["beta_done_on"])
      done && today >= ReleaseStages.production_on(done) ? :production : nil
    end
  end

  # Why the step must wait, empty when every gate passes. A fact that could not
  # be read is nil and holds: "we could not look" is not "nothing is wrong".
  def holds(facts:)
    reasons = shared_holds(facts)
    return reasons if facts[:rc_tag].nil?

    reasons << "the versionCode of #{facts[:rc_tag]} could not be read" if facts[:rc_code].nil?
    if facts[:expect_beta] && facts[:rc_code]
      if facts[:beta_has_rc].nil?
        reasons << "the beta track could not be read"
      elsif facts[:beta_has_rc] == false
        reasons << "the beta track's newest build is not #{facts[:rc_tag]} (versionCode #{facts[:rc_code]}): production promotes from beta"
      end
    end
    reasons << "the beta track could not be read" if facts[:check_beta] && facts[:beta_has_rc].nil?
    reasons << "Sentry: #{facts[:sentry]}" if facts[:sentry]
    Array(facts[:others_in_beta]).each do |other|
      reasons << "#{other} is still on the beta track; it moves to production first"
    end
    reasons.compact
  end

  # The gates both stores share (ADR 0033): the release-blocker list, fixes in
  # flight, the branch head being the RC, the RC built, CI green, the notes
  # written. Nothing platform-specific, so iOS (ios_train.rb) calls this too.
  def shared_holds(facts)
    return ["the release candidates of this version could not be read"] if facts[:rc_tag].nil? && facts[:rc_unreadable]
    return ["no release candidate has been built for this version"] if facts[:rc_tag].nil?

    reasons = []
    if facts[:blockers].nil?
      reasons << "the release-blocker list could not be read"
    else
      facts[:blockers].each { |item| reasons << "release-blocker: #{item}" }
    end
    if facts[:fix_prs].nil?
      reasons << "the open PRs into the branch could not be read"
    else
      facts[:fix_prs].each { |item| reasons << "fix in flight, a PR into the branch: #{item}" }
    end
    reasons << branch_reason(facts) if facts[:head_is_rc] != true
    reasons << rc_reason(facts) unless facts[:rc_built] == true
    reasons << ci_reason(facts) unless facts[:ci_green] == true
    reasons.compact
  end

  def branch_reason(facts)
    return "the branch head could not be compared with #{facts[:rc_tag]}" if facts[:head_is_rc].nil?

    "the branch moved after #{facts[:rc_tag]} was built: a newer candidate is needed"
  end

  def rc_reason(facts)
    return "#{facts[:rc_tag]} did not build or upload successfully (or its run could not be read)"
  end

  def ci_reason(facts)
    return "CI on the branch head is not green" if facts[:ci_green] == false

    "CI on the branch head could not be read"
  end
end

class ReleasePromotion
  Outcome = Struct.new(:version, :step, :status, :reasons)

  # Commands whose stdout a workflow captures into a variable (`$(ruby ...)`) and writes to GITHUB_OUTPUT or a gate. Their
  # stdout is the answer alone: every diagnostic goes to stderr. A diagnostic on stdout (a warning about a malformed
  # marker, say) reached GITHUB_OUTPUT as a second line and broke the output file (review on #1572). The test pins this
  # list against the workflows.
  CAPTURED_ANSWERS = %w[rc-track ios-retired retired].freeze

  def initialize(github:, git:, play:, sentry:, today:, apply:, out: $stdout, ios: nil)
    @github = github
    @git = git
    @play = play
    @sentry = sentry
    @ios = ios
    @today = today
    @apply = apply
    @out = out
  end

  # Every live version (internal or beta) whose step is due, in the order a
  # Sunday must run them: production before beta, so the beta track is free.
  def run(only: nil)
    records = live_records
    ordered = records.sort_by { |_, state| [state["stage"] == ReleaseStages::BETA ? 0 : 1, Gem::Version.new(state["version"])] }
    ordered.map do |issue, state|
      next nil if only && state["version"] != only

      unreadable = ReleaseStages.unreadable_dates_reason(state, ReleaseStages::PLAY_DATE_KEYS)
      if unreadable
        hold!(issue, state, [unreadable])
        next Outcome.new(state["version"], nil, :held, [unreadable])
      end
      step = ReleaseGates.due_step(state, @today)
      next Outcome.new(state["version"], nil, :not_due, []) unless step

      # A merge that happened but was never recorded (the issue update failed
      # after it): the branch is gone by now, so the gates could only hold.
      # Record it and retry the promotion alone.
      if step == :production
        merged = safe("merged release PR") { @github.merged_release_pr(state["version"]) }
        if merged
          state = state.merge("merged_on" => @today.iso8601, "release_pr" => merged, "rc_tag" => state["rc_tag"] || safe("latest RC") { @git.latest_rc(state["version"]) })
          if @apply
            persist(issue, state, "release/#{state['version']} was already merged into main (PR ##{merged}); retrying only the promotion to production.")
          end
          step = :play_retry
        end
      end

      # The merge already passed every gate; what is left is Play alone.
      facts = step == :play_retry ? retry_facts(state) : gather(state, step)
      reasons = step == :play_retry ? retry_holds(facts) : ReleaseGates.holds(facts: facts) + merge_holds(facts)
      unless reasons.empty?
        hold!(issue, state, reasons)
        next Outcome.new(state["version"], step, :held, reasons)
      end
      unless @apply
        if step == :production && facts[:conflicts]&.any?
          @out.puts "would self-resolve #{state['version']}: #{facts[:conflicts].join(', ')} as a union of both sides"
        else
          @out.puts "would #{step} #{state['version']}"
        end
        next Outcome.new(state["version"], step, :would_do, [])
      end
      problem, state = perform!(step, issue, state, facts)
      if problem
        hold!(issue, state, [problem])
        next Outcome.new(state["version"], step, :held, [problem])
      end
      Outcome.new(state["version"], step, :done, [])
    end.compact
  end

  # A hotfix took over the staged production rollout of this version (the upload lane
  # reports it). Play no longer rolls it out, so its issue is done: it closes, or it
  # waits for iOS exactly as `complete` does. A hotfix has no issue of its own, so this
  # is the only record of the release it replaced.
  # A production upload (or promotion) is about to take over the staged release `version`. Written BEFORE that
  # change, with the code it ships: once Play has it the old release is no longer listed, so a rerun could not
  # rediscover it. A mark changes no stage and closes nothing; finalize_superseded acts on it only once Play lists
  # `code` on production, which means that change really happened. A release with no issue has nothing to mark. A
  # release whose marker cannot be read is an error: the change must not go ahead with no recoverable identity.
  def mark_superseding(version, by, code)
    return @out.puts("#{version} is #{by}'s own release; nothing to supersede") if same_version?(version, by)

    issue, state = find(version)
    return @out.puts("no release issue for #{version}; nothing to mark") unless issue
    raise "the release issue for #{version} has no readable marker; the supersede cannot be recorded" unless state
    return if state["stage"] == ReleaseStages::DONE

    mark = { "by" => by, "code" => Integer(code) }
    return if state["superseding"] == mark

    ReleaseStages.save(@github, issue, state.merge("superseding" => mark))
  end

  # Finalizes every mark whose code Play lists on production (`production_codes`). Marks for changes that never
  # reached production stay pending: they say nothing about production. Run before a new change (reconciling what is
  # already confirmed) and after one (the new code is in the list).
  def finalize_superseded(production_codes)
    listed = Array(production_codes).map { |c| Integer(c) }
    @github.release_issues.each do |issue|
      state = state_of(issue)
      mark = state && state["superseding"]
      next unless mark.is_a?(Hash) && listed.include?(Integer(mark["code"]))

      version = issue["title"].delete_prefix(ReleaseStages.title(""))
      if same_version?(version, mark["by"])
        # A mark that names the release itself (an rc over its own release) supersedes nothing: drop it, close nothing.
        ReleaseStages.save(@github, issue, state.reject { |key, _| key == "superseding" })
        next
      end
      record_superseded(version, mark["by"])
    end
  end

  # Retires a version still in internal or beta that never reached production, because a newer release (`by`) carries
  # its changes (#1571). Its stage becomes done, so the nightly mergeability check and the one-beta-track hold stop
  # counting it (both read the live stages). The issue closes with what is true: it never shipped, and its changes ship
  # in `by`. Not record_superseded, whose message says the release was replaced in production. The release branch is
  # not deleted here: that is a push to a release branch, which the owner does by hand.
  #
  # `accept_not_carried`: the full SHAs of commits of the version that `by` lacks and the operator accepts (#1879).
  def retire(version, by, ios_never_built: false, accept_not_carried: [])
    return @out.puts("#{version} is #{by}'s own release; nothing to retire") if same_version?(version, by)
    raise ArgumentError, "#{by} must be a newer release than #{version}" unless Gem::Version.new(by) > Gem::Version.new(version)

    issue, state = find(version)
    return @out.puts("no release issue for #{version}; nothing to retire") unless issue
    raise "the release issue for #{version} has no readable marker; the retire cannot be recorded" unless state

    if state["production_started_on"] || state["completed_on"] || state["stage"] == ReleaseStages::PRODUCTION
      raise "#{version} has begun production; a release that reached production is superseded, not retired"
    end
    # iOS has its own track: an override can send it to production without a Play date (review on #1572). Its
    # production, and an iOS track still in flight, both refuse, whatever the Play dates say.
    if ios_production_started?(state)
      raise "#{version}'s iOS track has begun production; a release that reached production is superseded, not retired"
    end
    if ReleaseStages.ios_of(state) && ios_still_ramping?(state)
      raise "#{version}'s iOS track is still in flight; retire waits until it finishes or is superseded"
    end
    # A retirement already recorded for this version by this release is being finished (the save landed, the close did
    # not): production may have moved past the version since, and that must not stop the recovery. Only a new
    # retirement asks production, which is why the production check follows this one.
    recovering = recovery_of?(state, by)
    unless recovering
      # The marker alone cannot prove production never began: a Play promotion can succeed and its marker save fail,
      # leaving the version in beta. Play is asked what is on production (fail closed if it cannot be read).
      newest = @play.newest("production")
      floor = ReleasePromotion.version_code_floor(version)
      if newest >= floor
        raise "#{version} (versionCode #{floor}+) is on production or behind it (newest #{newest}): it has begun production, so it is superseded, not retired"
      end
    end

    if state["stage"] == ReleaseStages::DONE
      # Idempotent: a rerun after the save finishes the close if the first one failed, and says nothing new otherwise.
      return @out.puts("#{version} is already retired in #{state['retired_in']}; nothing to retire") if recovering && issue["state"].to_s.casecmp?("closed")
      raise "#{version} is #{state['stage']}, not a version still in internal or beta: retire applies only to those" unless recovering
    else
      raise "#{version} is in #{state['stage']}, not internal or beta: retire applies only to those" unless [ReleaseStages::INTERNAL, ReleaseStages::BETA].include?(state["stage"])
    end

    raise "no release issue for #{by}: the retire cannot say where #{version}'s changes ship" unless find(by).first
    # The replacement must be a live release. One the train already retired ships nothing, so the changes would point at a
    # version the guarded promotion refuses (review on #1572, round 9). Recorded retirements are followed to the live one.
    # A recorded retirement being finished is not a new one: its replacement may have retired since (into a newer release),
    # so the recovery accepts the replacement the marker records or the live release that its chain resolves to.
    unless recovering
      live = live_release_for(by)
      raise "#{by} was retired in favour of #{live}: retire names #{live}, the live release, not #{by}; nothing was retired" unless live == by
    end

    state = state.merge("stage" => ReleaseStages::DONE, "retired_in" => by, "holds" => []) unless state["stage"] == ReleaseStages::DONE
    # A dormant iOS track (internal, nothing uploaded, not in flight) ends with the release. The iOS run selects only its
    # internal and beta tracks, so an unmarked one would be picked again and hold on a closed issue. DONE is the marker
    # the iOS code already treats as ended (ios_still_ramping? and IosPromotion's live records).
    ios = ReleaseStages.ios_of(state)
    # A version with no iOS track (cut before ADR 0033) is checked too: the RC workflow's iOS job uploads its candidates
    # whether or not a track exists, and record-testflight writes nothing without one, so TestFlight is the only record
    # of such an upload (review on #1572). Only a version that has a track gets the track's marker written below.
    confirm_no_unrecorded_upload(version, ios_never_built: ios_never_built) unless ios && ios["stage"] == ReleaseStages::DONE
    state = state.merge(ReleaseStages::IOS_KEY => ios.merge("stage" => ReleaseStages::DONE, "retired_in" => by, "holds" => [])) \
      if ios && ios["stage"] != ReleaseStages::DONE
    # The RC workflow's jobs write the same marker and are not in retire's concurrency group (one pending run is all a
    # group keeps, so a queued halt or record could be dropped there). So retire refuses while a run of this version is
    # unfinished (#1589). Asked before the marker's last read below: a run that finished just now has already written,
    # and that read sees it. A run that starts after this answer is the window that stays (docs/RELEASING.md).
    runs = @github.unfinished_rc_runs(version)
    raise "a release candidate run of #{version} is queued or running (#{runs.join(', ')}); nothing was retired. " \
          "Run retire again when it has finished" unless runs.empty?
    # Compared after the runs: a commit pushed before that answer either has a run above or is on the branch read here. A
    # recorded retirement was compared before it was saved, and its branch may be deleted by now, so it is not compared again.
    if recovering
      @out.puts("#{version}'s retirement is already recorded: its commits are not compared again") unless accept_not_carried.empty?
    else
      accepted = confirm_carried(version, by, accept_not_carried)
      state = state.merge("not_carried" => accepted) unless accepted.empty?
    end
    # The check above read the marker earlier, and an upload can land in between (record-testflight writes the marker
    # from the upload job). The merge keeps a newer testflight_rc and the furthest stage, so DONE would be written over
    # it: the marker is read again here, and a track that took an upload is not ended. Nothing closes the window
    # between this read and the write's own read (#647).
    _issue, fresh = find(version)
    raise "#{version}'s marker cannot be read again; nothing was retired" unless fresh
    fresh_ios = ReleaseStages.ios_of(fresh)
    if fresh_ios && fresh_ios["stage"] != ReleaseStages::DONE && (fresh_ios["rc_tag"] || fresh_ios["testflight_rc"] || ios_still_ramping?(fresh))
      raise "#{version}'s iOS track took an upload while it was being retired; nothing was retired"
    end
    # The replacement this retirement keeps: the one the marker records once the write below lands. A recovery keeps the
    # replacement it recorded (a rerun naming a later live release does not move it), so the report and the close both say
    # this value, never the `by` the caller named (review on #1616).
    retained = state["retired_in"]
    # A dry run (DRY_RUN=true in retire-release.yml) runs every check above and stops here: nothing is saved or closed.
    unless @apply
      named = retained == by ? "" : " (named #{by}; the marker keeps the replacement it already records)"
      @out.puts("dry run: #{version} would be retired in favour of #{retained}#{named}: its marker would record #{retained}, " \
                "and its issue would close with that replacement. Nothing was saved or closed.")
      return
    end
    ReleaseStages.save(@github, issue, state) unless issue["body"] == ReleaseStages.render(state)
    # Another session may have written its own replacement after ours: the write has no precondition (#1589). The issue
    # is closed only with the replacement the marker records now, and not at all when that is not ours.
    _issue, recorded = find(version)
    recorded_by = recorded && recorded["retired_in"]
    raise "#{version}'s marker records #{recorded_by.inspect} as its replacement, not #{by}: another session retired it; " \
          "nothing was closed" unless recorded_by == by || recovery_of?(recorded, by)
    lacking = Array(recorded["not_carried"])
    exception = lacking.empty? ? "" : ", except the commits accepted as not carried: #{lacking.join(', ')}"
    @github.close_issue(issue["number"], "#{version} was retired without reaching production: its changes ship in #{recorded_by}#{exception}. Closed.")
    # The close is the last write this command makes, and a writer that read the marker before it can still write a whole
    # body over it (the lost update, #1596). Read it once more: a marker that no longer records the retirement fails the
    # job, visibly, rather than reporting a retirement that the production guard cannot see. The window after this read is
    # the remaining race, filed on its own (see docs/RELEASING.md, "Retiring a version").
    _issue, durable = find(version)
    kept = durable && durable["retired_in"]
    raise "#{version} was closed, but its marker now records #{kept.inspect}, not #{recorded_by}: the retirement is not " \
          "durable and the production guard cannot see it. Run retire again to finish it, and check the release issue." \
      unless kept == recorded_by
  end

  # Refuses unless `by` carries every commit of the version (ReleaseCarriage), and returns the SHAs accepted as
  # exceptions. An exception names a commit, never "all": one pushed after the operator looked is still refused, and so is
  # a SHA that is not missing, which is a typo or an answer to another state. A comparison that cannot be made raises,
  # whatever was accepted.
  def confirm_carried(version, by, accepted)
    result = @git.compare_carriage(version, by)
    if result.branch_deleted
      @out.puts("the release/#{version} branch is deleted: #{result.version_ref} stands for it, and a commit pushed after that candidate cannot be seen")
    end
    missing = result.missing.map(&:sha)
    unknown = accepted - missing
    raise "#{unknown.join(', ')}: accepted as not carried, but not among the commits #{by} lacks; nothing was retired" unless unknown.empty?

    left = result.missing.reject { |commit| accepted.include?(commit.sha) }
    unless left.empty?
      list = left.map { |c| "- #{c.sha} #{c.subject}#{c.hint ? "\n  compare with #{c.hint}: its patch differs" : ''}" }
      raise "#{by} does not carry #{left.size} commit#{left.size == 1 ? '' : 's'} of #{version} " \
            "(#{result.version_ref} compared with #{result.by_ref}); nothing was retired.\n#{list.join("\n")}\n" \
            "Forward each one into #{by}. If its change is there in another form, or is not wanted, accept every missing " \
            "commit by name: --accept-not-carried=#{missing.join(',')}"
    end
    @out.puts(missing.empty? ? "#{result.by_ref} carries every commit of #{result.version_ref}" \
                             : "accepted as not carried by #{result.by_ref}: #{missing.join(', ')}")
    missing
  end

  ACCEPT_NOT_CARRIED = "--accept-not-carried".freeze

  # The SHAs of --accept-not-carried=SHA[,SHA], [] without it. Full SHAs only, so an entry names one commit.
  def self.accepted_commits(args)
    given = args.select { |arg| arg.start_with?(ACCEPT_NOT_CARRIED) }
    given.flat_map do |arg|
      list = arg[/\A#{ACCEPT_NOT_CARRIED}=(\h{40}(?:,\h{40})*)\z/, 1]
      raise ArgumentError, "#{ACCEPT_NOT_CARRIED} takes full commit SHAs: #{ACCEPT_NOT_CARRIED}=SHA[,SHA]" unless list

      list.downcase.split(",")
    end.uniq
  end

  # Whether the marker already records a retirement that this command finishes: the version is DONE with a replacement,
  # and the replacement named now is that replacement or the live release its chain resolves to. A new retirement, one
  # the marker does not record, is judged on its own (its replacement must be live: #1572 round 9).
  def recovery_of?(state, by)
    return false unless state && state["stage"] == ReleaseStages::DONE && state["retired_in"]

    recorded = state["retired_in"]
    return true if recorded == by

    live_release_for(by) == live_release_for(recorded)
  rescue RuntimeError
    # A chain that cannot be read is not the one recorded: the caller's own refusal names the mismatch.
    false
  end

  # Whether the retire command ended this version's iOS track. The RC workflow asks before its TestFlight upload, so a
  # retired version is not uploaded after its retirement. An unreadable marker answers false, with a notice: the upload
  # then goes on as it did before this check, so a marker that cannot be read cannot stall iOS (and Play is not asked).
  def ios_retired_answer(version)
    _issue, state = find(version)
    return false unless state

    ios = ReleaseStages.ios_of(state)
    return retired_marker?(ios) if ios # the track carries the same two fields

    # No iOS track (cut before ADR 0033): retire recorded the retirement on the top-level marker and created no track,
    # so that marker is the answer. Without it the next branch push would upload to a closed version (review on #1572).
    retired_marker?(state)
  rescue StandardError => e
    warn "::notice::the iOS retirement of #{version} cannot be read (#{e.class}); the upload goes on as before"
    false
  end

  # Whether retire ended this version, asked at the production promote boundary (release.yml's promote job): the job
  # replays a candidate that was tagged earlier, so a retirement recorded after the tag must stop it here. This fails
  # CLOSED, unlike ios_retired_answer: a retired version must not reach production, and a release issue whose marker
  # cannot be read raises, which stops the step; rerunning the job asks again. A version with no release issue is not
  # retired, since retire needs an issue to have happened.
  def retired?(version)
    issue, state = find(version)
    return false unless issue
    raise "#{version}'s release marker cannot be read; nothing is promoted" unless state

    retired_marker?(state)
  end

  def retired_marker?(state)
    state["stage"] == ReleaseStages::DONE && !state["retired_in"].nil?
  end

  # An RC that reached TestFlight without its record is an upload, not an empty track: record-testflight runs with
  # continue-on-error, so a successful upload whose marker save failed leaves the marker showing nothing. Every RC tag of
  # the version is asked of App Store Connect (the same build lookup the iOS promotion makes). No RC tag means nothing
  # could have been uploaded. An answer that cannot be read refuses (it raises), so nothing is retired on a guess.
  #
  # App Store Connect's answer for a build is either "found, in any processing state" or "not found", and "not found" is
  # not proof that nothing was uploaded: a build can still be processing, or not yet listed. So when an RC tag exists
  # and TestFlight lists no build for it, the retirement refuses, unless the operator says that iOS never built this
  # version (ios_never_built). An RC cut before the iOS credentials were set has no build, and is the reason for that
  # flag; an RC whose upload is still being processed is the reason to wait and run again.
  def confirm_no_unrecorded_upload(version, ios_never_built: false)
    tags = @git.retire_rc_tags(version)
    return if tags.empty?
    raise "#{version}'s iOS track cannot be checked against TestFlight; nothing was retired" unless @ios

    tags.each do |tag|
      code = @git.version_code(tag)
      # With no key there is nothing to ask and nothing here could have uploaded, so the operator's word is all there is.
      if ios_never_built && !@ios.configured?
        @out.puts "TestFlight not checked for #{tag}: the App Store Connect key is not set, and ios_never_built was given"
        next
      end
      if @ios.build_listed?(version, code)
        raise "#{version}'s build #{code} (#{tag}) is on TestFlight but the iOS track has no record of it: nothing was " \
              "retired (record it, then the track is in flight)"
      end
      next if ios_never_built

      raise "TestFlight lists no build for #{tag} (versionCode #{code}), and #{version}'s iOS track has no record of one: " \
            "nothing was retired. If its iOS job is still processing the upload, wait for processing and run retire " \
            "again. If iOS never built this version's release candidates, run it again with --ios-never-built."
    end
  end

  # The lowest versionCode of a version's release candidates (major*1_000_000 + minor*10_000 + patch*100; rcN adds N).
  def self.version_code_floor(version)
    major, minor, patch = Gem::Version.new(version).segments
    major * 1_000_000 + minor * 10_000 + patch * 100
  end

  # Whether iOS's track has begun production: a production date, the production stage, or a phased ramp started.
  def ios_production_started?(state)
    track = ReleaseStages.ios_of(state)
    return false unless track

    !track["production_started_on"].nil? || track["stage"] == ReleaseStages::PRODUCTION || !track.dig("ramp", "phased_state").nil?
  end

  # Idempotent from any partial state: the end state is checked, not the marker. DONE with the
  # issue still open and not held for iOS means an earlier run saved the marker and its close
  # never landed, so this run closes it. The `superseding` mark stays after the save, so
  # finalize still finds the issue on that rerun. A comment lost after the save is not reposted.
  def record_superseded(version, by)
    return @out.puts("#{version} is #{by}'s own release; nothing to record") if same_version?(version, by)

    issue, state = find(version)
    return @out.puts("no release issue for #{version}; nothing to record") unless issue && state

    if state["stage"] == ReleaseStages::DONE
      closed = issue["state"].to_s.casecmp?("closed")
      return @out.puts("#{version} is already done; nothing to record") if closed || ios_still_ramping?(state)

      @github.close_issue(issue["number"], "#{version} was superseded in production by #{by}. Closed.")
      return
    end

    state = state.merge("stage" => ReleaseStages::DONE, "superseded_by" => by, "holds" => [])
    ReleaseStages.save(@github, issue, state)
    if ios_still_ramping?(state)
      @github.comment(issue["number"], "#{version} was superseded in production by #{by}: Play no longer rolls it out. The iOS phased release is still on its own track; this issue closes when it finishes.")
    else
      @github.close_issue(issue["number"], "#{version} was superseded in production by #{by}. Closed.")
    end
  end

  def same_version?(version, other)
    version.to_s.delete_prefix("v") == other.to_s.delete_prefix("v")
  end

  def complete(version)
    issue, state = find(version)
    return @out.puts("no release issue for #{version}; nothing to close") unless issue
    return @out.puts("the release issue for #{version} has no readable marker; nothing to close") unless state
    return @out.puts("#{version} is already done; nothing to close") if state["stage"] == ReleaseStages::DONE && issue["state"].to_s.casecmp?("closed")

    # The ramp reports a finished release every day, so an issue left open for iOS sees this again:
    # it keeps the day Play actually finished and says nothing new.
    if state["stage"] == ReleaseStages::DONE && ios_still_ramping?(state)
      return @out.puts("#{version} is already done on Play; the issue waits for iOS")
    end

    state = state.merge("stage" => ReleaseStages::DONE, "completed_on" => @today.iso8601, "holds" => [])
    if ios_still_ramping?(state)
      # iOS has its own track (ADR 0033); `complete_ios` in ios_promote.rb closes the issue when it finishes.
      # Comment first: if it fails, nothing is recorded and tomorrow's run tries again.
      @github.comment(issue["number"], "#{version} reached 100% of production on Play. The iOS phased release is still on its own track; this issue closes when it finishes.")
      ReleaseStages.save(@github, issue, state)
    else
      ReleaseStages.save(@github, issue, state)
      @github.close_issue(issue["number"], "#{version} reached 100% of production. Closed.")
    end
  end

  # The iOS RC job uploaded this RC to TestFlight internal (#604). Only the marker's iOS track changes:
  # no comment, because every RC push would add one. A re-run for the same tag changes nothing.
  #
  # An upload that was in flight when its version was retired is the exception (#1596): it is reported for a person and
  # nothing else. The marker is not written and the track is not put back in flight. The marker is asked again after the
  # save, which hands back what the issue says now, so a retirement that landed during this record is reported too.
  def record_testflight(tag)
    version = tag[/\Av(\d+\.\d+\.\d+)-rc\d+\z/, 1]
    raise ArgumentError, "expected vX.Y.Z-rcN, got #{tag.inspect}" unless version

    issue, state = find(version)
    return @out.puts("no release issue for #{version}; nothing to record") unless issue
    return @out.puts("the release issue for #{version} has no readable marker; nothing to record") unless state

    return report_late_upload(issue, state, tag, version) if upload_after_retirement?(state)

    track = ReleaseStages.ios_of(state)
    return @out.puts("#{version} has no iOS track (cut before ADR 0033); nothing to record") unless track
    return if track["testflight_rc"] == tag

    state = state.merge(ReleaseStages::IOS_KEY => track.merge("testflight_rc" => tag))
    ReleaseStages.save(@github, issue, state)
    @out.puts "recorded #{tag} on the iOS track of #{version}"
    report_late_upload(issue, state, tag, version) if upload_after_retirement?(state)
  end

  # release-rc.yml tagged a new candidate (#695). The release issue names the newest one, so its
  # "Latest RC" is not "none yet" while candidates exist. Only the marker's rc_tag changes: no
  # comment (every push adds a candidate), and an older tag never replaces a newer one. A
  # hotfix has no release issue, and that is not an error.
  def record_rc(tag)
    version = tag[/\Av(\d+\.\d+\.\d+)-rc\d+\z/, 1]
    raise ArgumentError, "expected vX.Y.Z-rcN, got #{tag.inspect}" unless version

    issue, state = find(version)
    return @out.puts("no release issue for #{version}; nothing to record") unless issue
    return @out.puts("the release issue for #{version} has no readable marker; nothing to record") unless state
    return if state["rc_tag"] && ReleaseStages.rc_number(state["rc_tag"]) >= ReleaseStages.rc_number(tag)

    state = state.merge("rc_tag" => tag)
    ReleaseStages.save(@github, issue, state)
    @out.puts "recorded #{tag} as the latest RC of #{version}"
  end

  # The Play track a new candidate goes to (release-rc.yml, #1519). A hotfix is
  # not uploaded when it is pushed (its merge sends it to production); a release
  # goes to the track of its stage, internal when it has no release issue yet.
  def rc_track(version, branch_kind)
    return "none" if branch_kind == "hotfix"

    issue, state = find(version)
    # Only a missing issue defaults to internal. An issue whose marker cannot be read has an unknown stage, and
    # guessing a track could send the fix to the wrong one (CodeRabbit round 1, #1530): fail, naming the issue.
    raise "the release issue for #{version} (##{issue["number"]}) has an unreadable marker; no track is chosen until it is repaired" if issue && state.nil?
    stage = state && state["stage"] || ReleaseStages::INTERNAL
    track = PlayTarget.resolve_track(branch: "release", stage: stage, override: nil)
    return track if PlayTarget::TRACKS.include?(track) && track != "production"

    warn "::warning::#{version} is in stage #{stage}: a new candidate is not uploaded to a track"
    "none"
  end

  # The track the candidate reached, written after its upload succeeded (#1519).
  def record_track(tag, track)
    version = tag[/\Av(\d+\.\d+\.\d+)-rc\d+\z/, 1]
    raise ArgumentError, "expected vX.Y.Z-rcN, got #{tag.inspect}" unless version
    raise ArgumentError, "track must be internal or beta, got #{track.inspect}" unless %w[internal beta].include?(track)

    issue, state = find(version)
    return @out.puts("no release issue for #{version}; nothing to record") unless issue
    # The upload has already happened. An issue whose marker is unreadable cannot record it, so the job fails
    # and a rerun records it once the marker is repaired, instead of finishing green without the track (CodeRabbit round 1).
    raise "the release issue for #{version} (##{issue["number"]}) has an unreadable marker; the track was not recorded, repair the marker and rerun this job" unless state

    # Judged against the marker as it is now, not the copy `find` read: a rerun of an older
    # candidate's record job must not take the track back from a newer candidate (#1519 audit).
    held = (ReleaseStages.parse(@github.issue_body(issue["number"])) || state)["rc_track"]
    if held.is_a?(Hash) && held["tag"] && ReleaseStages.rc_number(held["tag"]) > ReleaseStages.rc_number(tag)
      return @out.puts("#{tag} is older than the recorded #{held["tag"]}; keeping that record")
    end
    return @out.puts("#{tag} is already recorded on the #{track} track") if held == { "tag" => tag, "track" => track }

    state = state.merge("rc_track" => { "tag" => tag, "track" => track })
    ReleaseStages.save(@github, issue, state)
    @out.puts "recorded #{tag} on the #{track} track"
  end

  # release.yml promoted the version itself (the manual path): record it.
  def record_production(version)
    issue, state = find(version)
    return @out.puts("no release issue for #{version}; nothing to record") unless issue
    return @out.puts("the release issue for #{version} has no readable marker; nothing to record") unless state
    return if %w[production done].include?(state["stage"])

    state = state.merge("stage" => ReleaseStages::PRODUCTION, "production_started_on" => @today.iso8601, "holds" => [])
    ReleaseStages.save(@github, issue, state)
    @github.comment(issue["number"], "Promoted to production at 20% by release.yml (a manual merge, outside the Sunday step).")
  end

  private

  # Either record of a retirement: the version's, or its iOS track's.
  def upload_after_retirement?(state)
    ios = ReleaseStages.ios_of(state)
    retired_marker?(state) || (!ios.nil? && retired_marker?(ios))
  end

  # The log line comes first, so the run shows it even when the comment cannot be posted.
  def report_late_upload(issue, state, tag, version)
    by = state["retired_in"] || ReleaseStages.ios_of(state)["retired_in"]
    fact = "#{tag} reached TestFlight after #{version} was retired in #{by}"
    @out.puts "::warning::#{fact}: the iOS track stays ended, and a person must deal with the build"
    @github.comment(issue["number"], "#{fact}: its upload was already in flight. The iOS track stays ended, so no step " \
                                     "promotes this build. If testers should not have it, expire it in App Store Connect (TestFlight).")
  end

  # iOS is on the train for this version when it has an RC, a TestFlight upload, or has left its first stage,
  # and has neither finished nor been superseded. A version that never reached TestFlight is not waiting on
  # iOS (#430). An upload counts even while its external-beta step is held (#604): that is the case where
  # iOS can still advance after Play is done.
  def ios_still_ramping?(state)
    track = ReleaseStages.ios_of(state)
    return false unless track
    return false if track["stage"] == ReleaseStages::DONE || track["superseded_on"]

    !track["rc_tag"].nil? || !track["testflight_rc"].nil? || track["stage"] != ReleaseStages::INTERNAL
  end

  def live_records
    @github.release_issues.map { |issue| [issue, state_of(issue)] }
      .select { |_, state| state && [ReleaseStages::INTERNAL, ReleaseStages::BETA].include?(state["stage"]) }
  end

  def find(version)
    issue = @github.release_issues.find { |i| i["title"] == ReleaseStages.title(version) }
    return [nil, nil] unless issue

    [issue, state_of(issue)]
  end

  # The live release a version's retirement names: the version itself unless its own marker is retired, then the version
  # that retirement names, followed. A release whose marker cannot be read raises (nothing is retired on a guess), and so
  # does a chain that does not end in a live release (a loop, or too many hops).
  def live_release_for(version)
    current = version
    8.times do
      issue, state = find(current)
      raise "no release issue for #{current}; nothing was retired" unless issue
      raise "#{current}'s release marker cannot be read; nothing was retired" unless state
      return current unless state["stage"] == ReleaseStages::DONE && state["retired_in"]

      current = state["retired_in"]
    end
    raise "the retirements from #{version} do not end in a live release; nothing was retired"
  end

  # People edit the marker by hand to move a date, so it can stop parsing. That
  # version is skipped, loudly and by name, rather than crashing the step for
  # every other version (the train holds on it too, ReleaseStages.plan).
  def state_of(issue)
    ReleaseStages.parse(issue["body"])
  rescue JSON::ParserError
    @out.puts "::warning::the marker in issue ##{issue['number']} \"#{issue['title']}\" is not valid JSON; skipping it until it is fixed"
    nil
  end

  # Every fact the gates need. A read that fails becomes nil (holds), not a crash.
  def gather(state, step = nil)
    version = state["version"]
    branch = "#{ReleaseGates::BRANCH_PREFIX}#{version}"
    rc_read = false
    rc = safe("latest RC") { @git.latest_rc(version).tap { rc_read = true } }
    facts = {
      rc_tag: rc,
      rc_unreadable: !rc_read,
      step: step,
      rc_track: recorded_track(state, rc),
      others_in_beta: others_in_beta(version),
      blockers: safe("blockers") { @github.blockers(version) },
      fix_prs: safe("PRs into the branch") { @github.open_prs_into(branch) },
    }
    return facts unless rc

    head = safe("branch head") { @git.branch_head(version) }
    facts[:head] = head
    rc_sha = safe("RC commit") { @git.sha_of(rc) }
    facts[:head_is_rc] = head && rc_sha ? head == rc_sha : nil
    facts[:rc_built] = safe("RC run") { @github.run_conclusion(rc_sha, "release-rc.yml") == "success" } if rc_sha
    facts[:ci_green] = safe("CI") { head && @github.checks_green?(head) } if head
    facts[:rc_code] = safe("version code") { @git.version_code(rc) }
    facts[:sentry] = facts[:rc_code] ? sentry_hold(version, facts[:rc_code]) : nil
    # Only the RC workflow records a candidate's track (record-track), so a candidate uploaded to beta by hand
    # (play-promote upload) reads as not on beta. Ask Play before the beta step promotes it again: a second upload
    # of the same versionCode is a conflict, not a no-op.
    if step == :beta && facts[:rc_code] && facts[:rc_track] != "beta"
      facts[:check_beta] = true
      facts[:beta_has_rc] = safe("beta track") { @play.carries?("beta", facts[:rc_code]) }
    end
    # Production promotes from the beta track, so it must carry this RC before
    # anything is merged (#349): checked after the merge, a mismatch would
    # leave main released and Play not.
    if step == :production
      facts[:expect_beta] = true
      facts[:beta_has_rc] = facts[:rc_code] ? safe("beta track") { @play.carries?("beta", facts[:rc_code]) } : nil
      # Judged before the PR is opened, so a conflict git cannot resolve holds
      # with its paths named, rather than after a refused merge (#712). The
      # allow-listed ones are resolved at merge time, or named by a dry run.
      facts[:main] = safe("main") { @git.main_sha }
      facts[:conflicts] = facts[:main] && head ? safe("merge check") { @git.conflicts(facts[:main], head) } : nil
      # What main would ship that the RC binary was not built from (#1332). The candidate's commit, not the head:
      # they are equal here, because the head_is_rc gate holds otherwise.
      facts[:branch] = "#{ReleaseGates::BRANCH_PREFIX}#{version}"
      facts[:drift] = facts[:main] && rc_sha ? safe("merged tree") { @git.drift(facts[:main], rc_sha, version) } : nil
    end
    facts
  end

  # The merge into main has to be possible: no path outside the allow-list
  # conflicts, and git could say so. Only production merges, so only it asks.
  def merge_holds(facts)
    return [] unless facts.key?(:conflicts)

    reasons = []
    if facts[:conflicts].nil?
      reasons << "the merge into main could not be checked (git merge-tree)"
    else
      blocked = facts[:conflicts] - ReleaseMerge::ALLOWED_CONFLICTS
      unless blocked.empty?
        reasons << "merging into main conflicts in #{blocked.join(', ')}; only #{ReleaseMerge::ALLOWED_CONFLICTS.join(', ')} can be resolved by the promotion. Merge main into the release branch by hand (docs/RELEASING.md, \"A release branch conflicts with main\"), approve the new head, and the next Sunday retries"
      end
    end
    # #1332: main must not carry anything the RC binary was not built from (CHANGELOG.md and other versions'
    # release metadata excepted). Unreadable holds too: "we could not look" is not "nothing is wrong".
    if facts[:drift].nil?
      reasons << "the tree of main could not be compared with the release candidate"
    elsif facts[:drift].any?
      reasons << ReleaseMerge.drift_reason(facts[:drift], facts[:branch])
    end
    reasons
  end

  def retry_facts(state)
    rc = state["rc_tag"]
    { rc_tag: rc, rc_code: rc && safe("version code") { @git.version_code(rc) } }
  end

  def retry_holds(facts)
    facts[:rc_code] ? [] : ["the merged RC's versionCode could not be read"]
  end

  # Read again each time, not from the start of the run: a production step that
  # ran a moment ago has already left the beta track.
  def others_in_beta(version)
    live_records.map { |_, s| s }
      .select { |s| s["stage"] == ReleaseStages::BETA && s["version"] != version }
      .map { |s| s["version"] }
  end

  def sentry_hold(version, code)
    release = SentryGate.release_name(version_name: version, version_code: code)
    @sentry.hold(release)
  rescue StandardError => e
    "could not be asked (#{e.class}); holding until it can"
  end

  def safe(what)
    yield
  rescue StandardError => e
    @out.puts "could not read #{what}: #{e.class}"
    nil
  end

  # Returns nil when the step went through, or the reason it did not (the
  # version is then held with that reason, and retried next Sunday).
  def perform!(step, issue, state, facts)
    return promote_to_production!(issue, state, facts) if step == :play_retry

    version = state["version"]
    rc = facts[:rc_tag]
    if step == :beta
      # A candidate that went straight to beta (a fix RC on a version whose stage is
      # still internal, or a release cut to beta by hand) is already where this step
      # puts it: the step is a no-op, and the beta week starts when it arrived.
      already = facts[:rc_track] == "beta" || facts[:beta_has_rc] == true
      unless already
        problem = act("promote #{rc} to open beta") { @play.promote_to_beta(facts[:rc_code]) }
        return [problem, state] if problem
      end

      done = ReleaseStages.beta_done_day(@today)
      state = state.merge("stage" => ReleaseStages::BETA, "beta_done_on" => done.iso8601,
                          "production_on" => ReleaseStages.production_on(done).iso8601, "rc_tag" => rc, "holds" => [])
      persist(issue, state, already ? "#{rc} (versionCode #{facts[:rc_code]}) was already on open beta; the beta week starts now." : "Promoted #{rc} (versionCode #{facts[:rc_code]}) from internal to open beta.")
      [nil, state]
    else
      pr = nil
      problem = act("open the PR into main") { pr = @github.release_pr(version) || @github.open_release_pr(version) }
      return [problem, state] if problem

      problem, how = merge_into_main(version, pr, facts)
      return [problem, state] if problem

      # Recorded before Play is asked: if the promotion fails, the next run
      # retries only the promotion, and never merges again.
      state = state.merge("merged_on" => @today.iso8601, "release_pr" => pr, "rc_tag" => rc, "holds" => [])
      merged = "Merged release/#{version} into main (PR ##{pr})"
      merged += ", with CHANGELOG.md resolved as a union of both sides (#712)" if how == :union
      persist(issue, state, "#{merged}; release.yml tags v#{version}.")
      promote_to_production!(issue, state, facts)
    end
  end

  # The merge into main. GitHub is asked first, as always. Its refusal as not
  # mergeable is the one case with a known resolution: when every conflicting
  # path is allow-listed, the union is built from git objects and pushed as the
  # release App, with no force (#712). Returns [problem, how]: how is :gh or :union.
  def merge_into_main(version, pr, facts)
    @github.merge(pr, facts[:head])
    [nil, :gh]
  rescue StandardError => e
    return [failure("merge release/#{version} into main", e), nil] unless not_mergeable?(e)

    problem = self_resolve(version, pr, facts, e)
    problem ? [problem, nil] : [nil, :union]
  end

  def not_mergeable?(error)
    error.respond_to?(:reason) && error.reason.to_s.match?(/not mergeable/i)
  end

  # nil once the union is on main, otherwise the reason it is not (the version
  # is held with it). Nothing is pushed unless main is still the sha the merge
  # was built on.
  def self_resolve(version, pr, facts, refusal)
    refused = failure("merge release/#{version} into main", refusal)
    main = facts[:main]
    return refused unless main

    built = nil
    problem = act("build the merge commit for release/#{version}") do
      # The union is pushed only when it is exactly main's side plus CHANGELOG.md (#854): read back from the commit, not
      # trusted from the merge that built it. The manual path builds it the same way (ReleaseMerge.verified_union).
      built = ReleaseMerge.verified_union(@git, main: main, head: facts[:head], message: merge_message(version, pr))
    end
    return problem if problem
    # git sees a clean merge: GitHub's refusal is then not explained, and stays the reason.
    return refused if built[:status] == :clean
    return "#{refused}; git also conflicts in #{built[:conflicts].join(', ')}, which is not allow-listed" if built[:status] == :blocked
    return "#{refused}; the union of release/#{version} is not main's side plus CHANGELOG.md (#854): #{built[:reason]}; nothing was pushed" if built[:status] == :unverified

    @git.push_main(built[:commit], expected: main)
    nil
  rescue ReleaseMerge::MainMoved
    "main moved while release/#{version} was being merged; nothing was pushed, and the step is retried next Sunday"
  rescue StandardError => e
    failure("push the merged main", e)
  end

  def merge_message(version, pr)
    "Merge pull request ##{pr} from release/#{version}\n\nCHANGELOG.md is the union of both sides' version sections (#712)."
  end

  # Beta → production here, not in release.yml: the run then reaches a newer
  # version's beta step only once this one has left the beta track, so the
  # two never race for it (ADR 0030). The version stays `beta` until Play
  # took it, which is what keeps a failed promotion pending.
  def promote_to_production!(issue, state, facts)
    rc = facts[:rc_tag]
    problem = act("promote #{rc} from beta to production") { @play.promote_to_production(facts[:rc_code]) }
    return [problem, state] if problem

    state = state.merge("stage" => ReleaseStages::PRODUCTION, "production_started_on" => @today.iso8601, "holds" => [])
    persist(issue, state, "Promoted #{rc} (versionCode #{facts[:rc_code]}) from beta to production at 20%. The daily ramp takes it to 100%.")
    [nil, state]
  end

  # Runs one side effect. A failure becomes the hold's reason, without the
  # exception's message: a request error can carry a URL with a key in it.
  def act(what)
    yield
    nil
  rescue StandardError => e
    failure(what, e)
  end

  def failure(what, error)
    detail = error.respond_to?(:reason) && !error.reason.to_s.empty? ? ": #{error.reason}" : ""
    "could not #{what} (#{error.class}#{detail})"
  end

  # The track a candidate was recorded on, or nil. Only the candidate the marker names.
  def recorded_track(state, rc)
    record = state["rc_track"]
    return nil unless record.is_a?(Hash) && record["tag"] == rc

    record["track"]
  end

  def hold!(issue, state, reasons)
    line = reasons.map { |r| "- #{r}" }.join("\n")
    if reasons == Array(state["holds"])
      @out.puts "#{state['version']} held (unchanged): #{reasons.join('; ')}"
      return
    end
    @out.puts "#{state['version']} held: #{reasons.join('; ')}"
    return unless @apply

    state = state.merge("holds" => reasons)
    persist(issue, state, "Held, and will be retried next Sunday:\n\n#{line}")
  end

  def persist(issue, state, comment)
    ReleaseStages.save(@github, issue, state)
    @github.comment(issue["number"], comment)
  end
end

# The real adapters. Each shells out; none prints its arguments on failure.
module ReleasePromotionAdapters
  class Shell
    # A failed command. `reason` is the first line of its stderr with anything
    # shaped like a credential removed: GitHub's refusals ("Pull request is not
    # mergeable", "Required status check ...") are the one message worth
    # showing, and they carry no URL or key. Other errors stay class-only (act).
    class Failed < RuntimeError
      TOKEN = /\b(?:gh[pousr]_|github_pat_)[A-Za-z0-9_]+|[A-Za-z0-9_\-]{32,}|https?:\/\/\S+/.freeze

      attr_reader :reason # nil unless the command was gh

      def initialize(message, reason)
        super(message)
        @reason = reason
      end

      def self.reason_of(err)
        line = err.to_s.lines.map(&:strip).find { |l| !l.empty? }
        line.to_s.gsub(TOKEN, "[removed]")[0, 200]
      end
    end

    def self.capture(*cmd, stdin: nil, env: {})
      out, err, status = Open3.capture3(env, *cmd, stdin_data: stdin.to_s)
      unless status.success?
        # Only gh: its refusals are the message worth showing. A fastlane lane's
        # stderr (Play, App Store Connect) can name accounts and keys, so those
        # stay class-only.
        reason = cmd.first == "gh" ? Failed.reason_of(err) : nil
        raise Failed.new("#{cmd.first} exited #{status.exitstatus}", reason)
      end

      out.strip
    end
  end

  class GitHub
    def initialize(repo:, token:)
      @repo = repo
      @env = { "GH_TOKEN" => token }
    end

    def gh(*args, stdin: nil)
      Shell.capture("gh", *args, stdin: stdin, env: @env)
    end

    def release_issues
      # Every page: `gh issue list --limit` is a maximum, and a live issue
      # missed here would let a newer RC past the beta gate.
      out = gh("api", "--paginate", "repos/#{@repo}/issues?labels=release&state=all&per_page=100",
               "--jq", ".[] | select(.pull_request | not) | {number, title, body, state}")
      out.lines.map(&:strip).reject(&:empty?).map { |line| JSON.parse(line) }
    end

    def blockers(version)
      query = "repo:#{@repo} is:open label:release-blocker milestone:\"#{version}\""
      gh("api", "-X", "GET", "search/issues", "-f", "q=#{query}", "--jq", ".items[] | \"#\\(.number) \\(.title)\"").lines.map(&:strip).reject(&:empty?)
    end

    def open_prs_into(branch)
      JSON.parse(gh("pr", "list", "--repo", @repo, "--base", branch, "--state", "open", "--json", "number,title"))
        .map { |pr| "##{pr['number']} #{pr['title']}" }
    end

    def run_conclusion(sha, workflow)
      out = gh("api", "repos/#{@repo}/actions/workflows/#{workflow}/runs?head_sha=#{sha}&per_page=5", "--jq", ".workflow_runs[0].conclusion // \"\"")
      out.empty? ? nil : out
    end

    # The links of the version's release-rc.yml runs that have not finished: every status but completed. A failed
    # request raises, so the caller refuses rather than reading it as no run.
    def unfinished_rc_runs(version)
      gh("api", "--paginate", "repos/#{@repo}/actions/workflows/release-rc.yml/runs?branch=release/#{version}&per_page=100",
         "--jq", '.workflow_runs[] | select(.status != "completed") | .html_url').lines.map(&:strip).reject(&:empty?)
    end

    def checks_green?(sha)
      rows = gh("api", "--paginate", "repos/#{@repo}/commits/#{sha}/check-runs?filter=all&per_page=100", "--jq",
                ".check_runs[] | {id, name, status, conclusion}")
      ReleaseGates.checks_green?(rows.lines.map(&:strip).reject(&:empty?).map { |line| JSON.parse(line) })
    end

    def release_pr(version)
      pr_number(version, "open")
    end

    def merged_release_pr(version)
      pr_number(version, "merged")
    end

    # Only PRs whose head is this repository: a fork can open one from a branch
    # with the same name.
    def pr_number(version, state)
      number = gh("pr", "list", "--repo", @repo, "--base", "main", "--head", "release/#{version}", "--state", state,
                  "--json", "number,isCrossRepository", "--jq", "[.[]|select(.isCrossRepository|not)][0].number // \"\"")
      number.empty? ? nil : Integer(number)
    end

    def open_release_pr(version)
      body = "Ships **#{version}** to production (ADR 0030). Opened by the Sunday promotion (release-promote.yml). Merged with a merge commit by the release App; release.yml tags v#{version}, and the Sunday step promotes the beta build to production."
      gh("label", "create", "auto-release", "--repo", @repo, "--color", "1D76DB", "--description", "Merged by the Sunday promotion, which promotes it itself; release.yml does not (ADR 0030)", "--force")
      url = gh("pr", "create", "--repo", @repo, "--base", "main", "--head", "release/#{version}", "--title", "release: #{version}", "--label", "auto-release", "--body", body)
      Integer(url.split("/").last)
    end

    def merge(pr, head_sha)
      # --admin does not make this an admin merge: the token is the release
      # App's, a bypass actor on the main ruleset (ADR 0030), and the server
      # decides. Without it gh refuses client-side whenever the PR is BLOCKED
      # for want of the approval the App is exempt from ("the base branch policy
      # prohibits the merge"), before asking the server at all.
      gh("pr", "merge", pr.to_s, "--repo", @repo, "--merge", "--admin", "--match-head-commit", head_sha)
    end

    def issue_body(number)
      gh("issue", "view", number.to_s, "--repo", @repo, "--json", "body", "--jq", ".body")
    end

    def update_issue(number, body)
      gh("issue", "edit", number.to_s, "--repo", @repo, "--body-file", "-", stdin: body)
    end

    def comment(number, body)
      gh("issue", "comment", number.to_s, "--repo", @repo, "--body-file", "-", stdin: body)
    end

    def close_issue(number, body)
      gh("issue", "close", number.to_s, "--repo", @repo, "--comment", body)
    end
  end

  class Git
    # The newest RC that exists, here or on origin (#1591). A checkout that lacks a pushed tag must not name an older RC
    # as the build it promotes or records. The newer tag's commit is then unknown here, and the step holds on that.
    # An unreadable origin raises, for the same reason as in retire_rc_tags.
    def latest_rc(version)
      retire_rc_tags(version).max_by { |tag| tag[/-rc(\d+)\z/, 1].to_i }
    end

    def rc_tags(version)
      Shell.capture("git", "tag", "-l", "v#{version}-rc*").lines.map(&:strip).reject(&:empty?)
    end

    # Every RC tag of a version that exists, on this checkout or on origin. Local tags alone miss an RC the RC workflow
    # pushed from another checkout, and then an empty set would skip TestFlight. origin is read with ls-remote, and an
    # unreadable origin raises, so nothing is judged on a partial answer. Only vX.Y.Z-rcN names are RC tags.
    def retire_rc_tags(version)
      remote = Shell.capture("git", "ls-remote", "--tags", "origin", "refs/tags/v#{version}-rc*").lines.map do |line|
        line.split("\t", 2).last.to_s.strip.delete_prefix("refs/tags/")
      end
      names = (rc_tags(version) + remote).reject { |tag| tag.empty? || tag.end_with?("^{}") }
      names.uniq.select { |tag| tag.match?(/\Av#{Regexp.escape(version)}-rc\d+\z/) }.sort
    end

    # What release `by` lacks of `version` (#1879). Raises when that cannot be read.
    def compare_carriage(version, by)
      ReleaseCarriage::Repo.new.compare(version, by)
    end

    def sha_of(ref)
      Shell.capture("git", "rev-parse", "#{ref}^{commit}")
    end

    def branch_head(version)
      Shell.capture("git", "rev-parse", "origin/release/#{version}")
    end

    def version_code(tag)
      Integer(Shell.capture("scripts/release/version-code.sh", tag))
    end

    # The merge check (#712). All of it reads or writes git objects, except
    # push_main, the one call that moves main, and it is a plain push.
    def main_sha
      ReleaseMerge::Repo.new.main_sha
    end

    def conflicts(main, branch)
      ReleaseMerge::Repo.new.conflicts(main, branch)
    end

    def merge_commit(main, branch, message:)
      ReleaseMerge::Repo.new.merge_commit(main, branch, message: message)
    end

    # #1332: what main would ship that the candidate was not built from. Object reads only.
    def drift(main, built_from, version)
      ReleaseMerge::Repo.new.drift(main, built_from, version)
    end

    def push_main(sha, expected:)
      ReleaseMerge::Repo.new.push_main(sha, expected: expected)
    end

    def verify_union(commit, main:, head:)
      ReleaseMerge::Repo.new.verify_union(commit, main: main, head: head)
    end
  end

  class Play
    def initialize(env)
      @env = env
    end

    # Internal → open beta, for the RC with this versionCode.
    def promote_to_beta(version_code)
      Shell.capture("bundle", "exec", "fastlane", "android", "beta", "version_code:#{version_code}", env: @env)
    end

    # Whether the track's newest release is this versionCode.
    def carries?(track, version_code)
      Dir.mktmpdir do |dir|
        file = File.join(dir, "latest")
        Shell.capture("bundle", "exec", "fastlane", "android", "track_latest", "track:#{track}",
                      env: @env.merge("TRACK_RESULT_FILE" => file))
        File.read(file).strip == version_code.to_s
      end
    end

    # The newest versionCode on a track, from the same lane as carries?. Raises when the answer is not a number, so
    # a caller that needs it refuses rather than guessing.
    def newest(track)
      Dir.mktmpdir do |dir|
        file = File.join(dir, "latest")
        Shell.capture("bundle", "exec", "fastlane", "android", "track_latest", "track:#{track}",
                      env: @env.merge("TRACK_RESULT_FILE" => file))
        self.class.parse_newest(track, File.read(file))
      end
    end

    # The lane's file holds one number, the newest versionCode on the track. Empty, a non-number or a blank is refused:
    # a failed or truncated write must never read as a track with no release.
    def self.parse_newest(track, text)
      text = text.strip
      raise "the #{track} track's newest versionCode could not be read" unless text.match?(/\A\d+\z/)

      text.to_i
    end

    # Open beta → production at 20%, for the RC with this versionCode.
    def promote_to_production(version_code)
      Shell.capture("bundle", "exec", "fastlane", "android", "promote", "rollout:0.2", "version_code:#{version_code}", env: @env)
    end
  end

  # App Store Connect, read only: whether a build with this versionCode is on TestFlight for the version. Raises when the
  # key is not set or the answer cannot be read.
  class AppStore
    BUNDLE_ID = "com.codingpit.muviss".freeze
    KEYS = { key_id: "APP_STORE_CONNECT_KEY_ID", issuer_id: "APP_STORE_CONNECT_ISSUER_ID",
             key_pem: "APP_STORE_CONNECT_KEY_P8" }.freeze

    # transport and token_source exist for the tests, which drive this adapter over a scripted answer; production uses the
    # real HTTP transport and the key.
    def initialize(env, transport: nil, token_source: nil)
      @env = env
      @transport = transport
      @token_source = token_source
    end

    # Whether TestFlight lists a build of this version and code, in any processing state. The lookups are strict: a
    # failed answer (a 404 included) raises, and only a successful empty list is "no build".
    def configured?
      missing_keys.empty?
    end

    def missing_keys
      KEYS.values.select { |name| @env[name].to_s.empty? }
    end

    def build_listed?(version, code)
      missing = missing_keys
      raise "the App Store Connect key is not set (#{missing.join(', ')}): TestFlight cannot be checked" unless missing.empty?

      client = AppStoreConnect::Client.new(**connection)
      app = client.app_id(BUNDLE_ID, strict: true)
      raise "App Store Connect has no app for #{BUNDLE_ID}; TestFlight cannot be checked" unless app

      !client.build_ids(app, version, code).empty?
    end

    def connection
      args = KEYS.to_h { |arg, name| [arg, @env.fetch(name)] }
      args[:transport] = @transport if @transport
      args[:token_source] = @token_source if @token_source
      args
    end
  end

  class Sentry
    def hold(release)
      SentryGate.check(org: ENV["SENTRY_ORG"], token: ENV["SENTRY_AUTH_TOKEN"], release: release)
    end
  end
end

if __FILE__ == $PROGRAM_NAME
  command, *args = ARGV
  repo = ENV.fetch("GH_REPO") { ENV.fetch("GITHUB_REPOSITORY", "") }
  token = ENV["GH_TOKEN"].to_s
  github = ReleasePromotionAdapters::GitHub.new(repo: repo, token: token)
  case command
  when "run"
    apply = ENV["DRY_RUN"] == "false"
    if apply && ENV["PLAY_SERVICE_ACCOUNT_JSON"].to_s.empty?
      puts "::notice::PLAY_SERVICE_ACCOUNT_JSON is not set; nothing to promote."
      exit 0
    end
    promotion = ReleasePromotion.new(
      github: github,
      git: ReleasePromotionAdapters::Git.new,
      play: ReleasePromotionAdapters::Play.new(ENV.to_h.select { |k, _| %w[PLAY_SERVICE_ACCOUNT_JSON PLAY_RELEASE_STATUS].include?(k) }),
      sentry: ReleasePromotionAdapters::Sentry.new,
      today: Date.today,
      apply: apply,
    )
    puts(apply ? "Applying (DRY_RUN=false)." : "Dry run: no change is made (set DRY_RUN=false to act).")
    outcomes = promotion.run(only: ENV["VERSION"].to_s.empty? ? nil : ENV["VERSION"])
    outcomes.each { |o| puts "#{o.version}: #{o.status}#{o.step ? " (#{o.step})" : ''}" }
    if (summary = ENV["GITHUB_STEP_SUMMARY"])
      File.open(summary, "a") { |f| outcomes.each { |o| f.puts "- #{o.version}: #{o.status}#{o.step ? " (#{o.step})" : ''}#{o.reasons.empty? ? '' : " — #{o.reasons.join('; ')}"}" } }
    end
  when "complete", "record-production", "record-testflight", "record-rc", "record-track", "rc-track", "record-superseded", "retire", "ios-retired", "retired", "mark-superseding", "finalize-superseded"
    # The captured answers (ReleasePromotion::CAPTURED_ANSWERS) print their answer on stdout for $(...): all diagnostics
    # go to stderr there, and everything else goes to stdout.
    # The retire command reads Play (the production track) and TestFlight, so it gets the same adapters the run does.
    promotion = ReleasePromotion.new(github: github, git: ReleasePromotionAdapters::Git.new,
                                     play: ReleasePromotionAdapters::Play.new(ENV.to_h.select { |k, _| %w[PLAY_SERVICE_ACCOUNT_JSON PLAY_RELEASE_STATUS].include?(k) }),
                                     sentry: nil, today: Date.today,
                                     # Only retire has a dry run (DRY_RUN=true); the other commands always act.
                                     apply: command != "retire" || ENV["DRY_RUN"] != "true",
                                     out: ReleasePromotion::CAPTURED_ANSWERS.include?(command) ? $stderr : $stdout,
                                     ios: ReleasePromotionAdapters::AppStore.new(ENV.to_h))
    case command
    when "complete" then promotion.complete(args.fetch(0))
    when "record-production" then promotion.record_production(args.fetch(0))
    when "record-superseded" then promotion.record_superseded(args.fetch(0), args.fetch(1))
    when "retire" then promotion.retire(args.fetch(0), args.fetch(1), ios_never_built: args.include?("--ios-never-built"),
                                                     accept_not_carried: ReleasePromotion.accepted_commits(args))
    when "ios-retired" then puts(promotion.ios_retired_answer(args.fetch(0)) ? "true" : "false")
    when "retired" then puts(promotion.retired?(args.fetch(0)) ? "true" : "false")
    when "mark-superseding" then promotion.mark_superseding(args.fetch(0), args.fetch(1), args.fetch(2))
    when "finalize-superseded" then promotion.finalize_superseded(args.fetch(0, "").split(",").reject(&:empty?))
    when "record-rc" then promotion.record_rc(args.fetch(0))
    when "record-track" then promotion.record_track(args.fetch(0), args.fetch(1))
    when "rc-track" then puts promotion.rc_track(args.fetch(0), args.fetch(1, "release"))
    else promotion.record_testflight(args.fetch(0))
    end
  else
    warn "usage: release_promote.rb run | complete X.Y.Z | record-production X.Y.Z | mark-superseding X.Y.Z BY CODE | finalize-superseded CODE[,CODE...] | record-superseded X.Y.Z BY | retire X.Y.Z BY [--ios-never-built] [--accept-not-carried=SHA[,SHA]] | record-testflight vX.Y.Z-rcN | record-rc vX.Y.Z-rcN | record-track vX.Y.Z-rcN TRACK | rc-track X.Y.Z [release|hotfix]"
    exit 2
  end
end
