#!/usr/bin/env bash
# Fork-only: never sent to floci-io/floci (see FORK.md). The spend check before a measurement on
# AWS: confirms the profile's session, prints what the month has cost so far as Cost Explorer
# reports it, and fails when that cost, plus the measurement's estimated cost when given, or the
# estimate alone, reaches the cap.
#
#   fork/aws-spend.sh <profile> [estimated cost]
#
# The cap is 20 in the currency Cost Explorer reports (20 USD is under the 20 euro a month that
# measurements may cost), and the estimate is in the same currency. It makes two calls, sts
# get-caller-identity and one Cost Explorer get-cost-and-usage (0.01 USD a request), and creates
# nothing.
set -euo pipefail

readonly CAP=20
readonly ESTIMATE='^[0-9]+([.][0-9]+)?$'
readonly AMOUNT='^-?[0-9]+([.][0-9]*)?([eE][-+]?[0-9]+)?$'

die() {
    echo "aws-spend: $*" >&2
    exit 1
}

if [ $# -lt 1 ] || [ $# -gt 2 ] || [ -z "$1" ]; then
    die "usage: fork/aws-spend.sh <profile> [estimated cost]"
fi
profile=$1
estimate=${2:-0}
[[ $estimate =~ $ESTIMATE ]] || die "the estimated cost is a number, such as 0.50: $estimate"
command -v aws >/dev/null || die "the AWS CLI is not installed"

aws sts get-caller-identity --profile "$profile" >/dev/null ||
    die "profile $profile has no valid session: run the login first"

# Cost Explorer's days are UTC days, and its end date is exclusive: tomorrow takes today in.
today=$(date -u +%F)
start=${today%-*}-01
end=$(date -u -d "$today + 1 day" +%F)
answer=$(aws ce get-cost-and-usage --profile "$profile" \
    --time-period "Start=$start,End=$end" --granularity MONTHLY --metrics UnblendedCost \
    --query 'ResultsByTime[0].Total.UnblendedCost.[Amount,Unit]' --output text) ||
    die "Cost Explorer did not answer for profile $profile"
read -r amount unit <<<"$answer"
if ! [[ $amount =~ $AMOUNT ]] || [ -z "${unit:-}" ]; then
    die "Cost Explorer's answer carries no month-to-date cost: $answer"
fi

echo "aws-spend: month to date for profile $profile, $start through $today (UTC): $amount $unit"
echo "aws-spend: Cost Explorer's data can lag up to 24 hours behind the spend"
spend="$amount $unit"
if [ $# -eq 2 ]; then
    spend="$(LC_ALL=C awk -v a="$amount" -v e="$estimate" 'BEGIN {
        sum = sprintf("%.10f", a + e)
        sub(/0+$/, "", sum)
        sub(/\.$/, "", sum)
        print sum
    }') $unit with the estimate of $estimate $unit"
fi
if LC_ALL=C awk -v a="$amount" -v e="$estimate" -v cap="$CAP" 'BEGIN { exit !(a + e >= cap) }'; then
    die "$spend reaches the cap of $CAP $unit: no measurement"
fi
# Refunds and credits can make the month-to-date negative, so the sum alone could pass an estimate
# that reaches the cap by itself.
if LC_ALL=C awk -v e="$estimate" -v cap="$CAP" 'BEGIN { exit !(e >= cap) }'; then
    die "the estimate of $estimate $unit reaches the cap of $CAP $unit: no measurement"
fi
echo "aws-spend: $spend, under the cap of $CAP $unit"
