"""One line per check, with the effects that saw it."""
import collections,sys,re
r=collections.OrderedDict(); other=0
for f in sys.argv[1:]:
    for l in open(f,errors='replace'):
        p=l.rstrip('\n').split(' | ')
        if len(p)<3: other+=1; continue
        what,_,seen=p[2].partition(': '); r.setdefault((p[1],what),collections.OrderedDict()).setdefault(seen,[]).append(p[0])
last=None
for (rules,w),o in r.items():
    if rules!=last: print('=====',rules); last=rules
    print('*',w)
    for seen,who in o.items(): print('     ',(', '.join(who) if len(who)<4 else 'all four'),'->',seen[:330])
if other: print('(',other,'other lines )')
