# Which Google Play track a candidate goes to, and whether Play will take it there
# (ADR 0030, amendment 2026-12-12). Pure Ruby, so it is table-tested without
# credentials (fastlane/test/play_target_test.rb).
#
# The refusal rule is the one the evidence shows: Play refuses an upload to a track
# when its versionCode is below the newest versionCode already on that track
# ("does not allow any existing users to upgrade"). Observed 2026-12-12: 1.8.0-rc2
# (1080002) and 1.7.1-rc2 (1070102) were refused on internal, which held 1.9.0-rc1
# (1090001). Whether a lower code on one track is also refused by a higher code on
# another track is NOT established; this module checks only the same track, which
# is what the evidence covers.
module PlayTarget
  TRACKS = %w[internal beta production].freeze

  # The stage of a release/* version: where its candidate normally goes (ADR 0030).
  STAGE_TRACK = { "internal" => "internal", "beta" => "beta", "production" => "production" }.freeze

  module_function

  # candidate: versionCode of the RC being placed.
  # branch: "release" or "hotfix".
  # stage: the version's stage for a release/* branch ("internal", "beta", "production");
  #        ignored for a hotfix.
  # track_codes: { "internal" => [codes], "beta" => [...], "production" => [...] }.
  # override: nil/"auto", or an explicit track name.
  # production_staged: the user fraction of production's release that is staged
  #        (inProgress or halted) right now, or nil when none is. A hotfix to
  #        production replaces that release and takes its fraction; with none
  #        staged it ships at 100% (owner decision, 2026-12-12).
  #
  # Returns { track:, action: :upload | :promote | :noop | :refuse, reason:, fraction:, from: }.
  #   fraction is the user fraction to upload at; nil means a completed release
  #   (or a non-production track), so no rollout is set.
  #   :noop    the track already holds this exact code: nothing to upload.
  #   :promote the code is on another track (from:): Play allows one versionCode per app, so it is promoted, not
  #            uploaded again.
  #   :refuse  the track's newest code is above the candidate: Play would refuse it.
  def decide(candidate:, branch:, stage: nil, track_codes: {}, override: nil, fraction: 0.2, production_staged: nil)
    code = Integer(candidate)
    track = resolve_track(branch: branch, stage: stage, override: override)
    codes = Array(track_codes[track]).map { |c| Integer(c) }

    return result(track, :noop, "versionCode #{code} is already on #{track}") if codes.include?(code)

    newest = codes.max
    if newest && code < newest
      return result(track, :refuse,
                    "versionCode #{code} is below #{track}'s newest #{newest}; Play refuses a lower code on #{track}")
    end

    # A candidate for a line that is not production must be above production's newest too. Whether Play
    # refuses a lower code on one track because another track holds a higher one is not established (the
    # header), so the rule is kept conservative: a line behind production is refused by name, not uploaded.
    production_newest = Array(track_codes["production"]).map { |c| Integer(c) }.max
    if track != "production" && production_newest && code < production_newest
      return result(track, :refuse,
                    "versionCode #{code} is below production's newest #{production_newest}; a #{track} candidate " \
                    "must be above what production has, so the line is behind production and needs a person")
    end

    fraction = if track == "production" && branch == "hotfix"
                 production_staged || 1.0
               elsif track == "production"
                 fraction
               end
    # Play allows one versionCode per app, across every track: a code already uploaded to another track cannot be
    # uploaded again, only promoted there. So the artifact moves from the track that holds it.
    from = TRACKS.find { |name| name != track && Array(track_codes[name]).map { |c| Integer(c) }.include?(code) }
    if from
      return result(track, :promote,
                    "promoting #{code} from #{from} to #{track}#{fraction_note(track, fraction)}: Play has it already",
                    fraction, from: from)
    end

    reason = if track == "production" && branch == "hotfix"
               production_staged ? "uploading #{code} to production, replacing the staged release at #{production_staged}" :
                                   "uploading #{code} to production at 100%: no release is staged"
             else
               "uploading #{code} to #{track}#{fraction_note(track, fraction)}"
             end
    result(track, :upload, reason, fraction)
  end

  # The track a release candidate belongs on now (#1527). Its track was chosen from the version's stage when it was
  # tagged, and the Sunday step can promote the version to beta while the candidate builds. Play itself says so: beta
  # then carries a build of the same version, and a fix left on internal would miss the beta testers. Only internal
  # follows; any other track stays as requested.
  def track_now(requested:, candidate:, track_codes:)
    return requested unless requested == "internal"

    # A versionCode is major*1_000_000 + minor*10_000 + patch*100 + rc, so the hundreds name the version.
    version = Integer(candidate) / 100
    Array(track_codes["beta"]).any? { |c| Integer(c) / 100 == version } ? "beta" : requested
  end

  # Whether the track already holds this exact code (#1520): a re-run or a second
  # promotion asks again, and must not upload or promote the same code twice.
  def already_on?(track_codes:, track:, code:)
    Array(track_codes[track]).map { |c| Integer(c) }.include?(Integer(code))
  end

  # The promote lane's source decision (CodeRabbit round 1, #1531). Production already holding the candidate is a
  # no-op, and it is checked first: a rerun must succeed after beta or internal have moved on. Otherwise the candidate
  # comes from beta, or from internal when the caller allows it and internal's latest is that exact code; anything
  # else is refused. Without a code there is nothing to check, so the source is beta as before.
  def promotion_plan(expected:, production_codes:, beta_latest:, internal_latest:, allow_internal:)
    return { action: :promote, source: "beta" } if expected.nil?
    return { action: :noop } if already_on?(track_codes: { "production" => production_codes }, track: "production", code: expected)
    return { action: :promote, source: "beta" } if beta_latest == expected
    return { action: :promote, source: "internal" } if allow_internal && internal_latest == expected

    shown = allow_internal && internal_latest ? ", internal's is #{internal_latest}" : ""
    { action: :refuse, reason: "Beta track's latest is #{beta_latest.inspect}#{shown}, but the approved RC is #{expected}" }
  end

  def resolve_track(branch:, stage:, override:)
    if override && override != "auto"
      raise ArgumentError, "unknown track #{override.inspect}" unless TRACKS.include?(override)
      return override
    end
    return "production" if branch == "hotfix"
    raise ArgumentError, "unknown branch kind #{branch.inspect}" unless branch == "release"

    STAGE_TRACK.fetch(stage.to_s) { raise ArgumentError, "unknown stage #{stage.inspect}" }
  end

  def fraction_note(track, fraction)
    track == "production" ? " at #{fraction}" : ""
  end

  def result(track, action, reason, fraction = nil, from: nil)
    { track: track, action: action, reason: reason, fraction: fraction, from: from }
  end
end
