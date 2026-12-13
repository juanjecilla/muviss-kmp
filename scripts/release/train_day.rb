# Is this run on the train day? (release-train.yml, #714)
#
# A scheduled run is judged by the UTC day of the time it was scheduled for, not
# the time it started: the nightly cron is 23:00 UTC and GitHub can start it
# hours late, past midnight. Judging the run's own clock put a Monday 23:00 run
# that started at 02:24 on Tuesday on the wrong day. The schedule's time is the
# run's time less SLOT_HOUR hours: the cron fires at SLOT_HOUR:00 UTC, so any
# start from the slot up to 24h later lands on the slot's own UTC day. A fixed
# lag bound (6h, #714) failed on a 7h47m late start (#1050).
# A dispatch always runs.
#
#   ruby scripts/release/train_day.rb EVENT TRAIN_DAY [EPOCH]
#       prints true or false
#   ruby scripts/release/train_day.rb --scheduled-date [EPOCH]
#       prints the UTC date (YYYY-MM-DD) the run was scheduled for
#
# TRAIN_DAY is an ISO weekday, 1 (Monday) to 7 (Sunday). EPOCH is the instant to
# judge, in seconds, default now. The workflow reads the clock once and passes
# it to both forms, so the run decision and the scheduled date agree.
require "time"

module TrainDay
  # The hour of release-train.yml's cron ('0 23 * * *'); keep them equal.
  SLOT_HOUR = 23

  module_function

  def run?(event:, train_day:, now:)
    return true unless event == "schedule"

    day = Integer(train_day, exception: false)
    raise ArgumentError, "the train day must be 1 to 7, got #{train_day.inspect}" unless day&.between?(1, 7)

    iso_weekday(scheduled(now)) == day
  end

  # The UTC calendar day a run is scheduled for; the missed-cut check uses it.
  def scheduled_date(now:)
    scheduled(now).strftime("%F")
  end

  def scheduled(now)
    (now - (SLOT_HOUR * 3600)).utc
  end

  # Ruby's wday has Sunday as 0; ISO has it as 7.
  def iso_weekday(time)
    time.wday.zero? ? 7 : time.wday
  end
end

if __FILE__ == $PROGRAM_NAME
  def instant(epoch) = epoch ? Time.at(Integer(epoch)).utc : Time.now.utc

  if ARGV.first == "--scheduled-date"
    _, epoch = ARGV
    puts TrainDay.scheduled_date(now: instant(epoch))
  else
    event, train_day, epoch = ARGV
    abort "usage: train_day.rb EVENT TRAIN_DAY [EPOCH] | train_day.rb --scheduled-date [EPOCH]" unless event && train_day

    puts TrainDay.run?(event: event, train_day: train_day, now: instant(epoch))
  end
end
