#!/bin/sh
# Перегенерировать эталон: ./render.sh ~/svn/ansible-spb-1
set -eu
cd "$(dirname "$0")"
ANSIBLE_SPB_1=$1 ansible-playbook -i inventory.yml render.yml
for f in ../*.conf; do sed -i.bak 's/10\.16\./10.116./g' "$f" && rm -f "$f.bak"; done
