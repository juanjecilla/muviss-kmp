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
  #
  # Returns { track:, action: :upload | :noop | :refuse, reason: }.
  #   :noop    the track already holds this exact code: nothing to upload.
  #   :refuse  the track's newest code is above the candidate: Play would refuse it.
  def decide(candidate:, branch:, stage: nil, track_codes: {}, override: nil, fraction: 0.2)
    code = Integer(candidate)
    track = resolve_track(branch: branch, stage: stage, override: override)
    codes = Array(track_codes[track]).map { |c| Integer(c) }

    return result(track, :noop, "versionCode #{code} is already on #{track}") if codes.include?(code)

    newest = codes.max
    if newest && code < newest
      return result(track, :refuse,
                    "versionCode #{code} is below #{track}'s newest #{newest}; Play refuses a lower code on #{track}")
    end

    result(track, :upload, "uploading #{code} to #{track}#{fraction_note(track, fraction)}")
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

  def result(track, action, reason)
    { track: track, action: action, reason: reason }
  end
end
