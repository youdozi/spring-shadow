import struct,glob,sys,os
for f in sorted(glob.glob(sys.argv[1]+'/**/*-*.bin',recursive=True)):
  if 'telemetry' in f: continue
  d=list(struct.iter_unpack('>qqB',open(f,'rb').read()))
  long=[(i//120,round((x[1]-x[0])/1e6,1)) for i,x in enumerate(d) if x[2]<4 and x[1]-x[0]>5e6]
  lag=[(i//120,round((x[0]-i*1e9/120)/1e6,1)) for i,x in enumerate(d) if x[2]<4 and x[0]-i*1e9/120>5e6]
  miss=sum(x[2]>=4 for x in d)
  if long or lag or miss: print('/'.join(f.split('/')[-3:]),'missed',miss,'originals>5ms',long[:6],'startlag>5ms',lag[:6])
print('files done',sys.argv[1])
