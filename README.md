# DeltaEncoder
Compressing images by quantizing data, extracting delta values, and then doing compression on the delta values.  Originally the focus was on the deltas, but now concerned more with the entropy encoding. 

## Build and run

Compile the `.java` files with any JDK 8 or later, then run the programs
directly:

```
javac *.java
java DeltaWriter image.png         # compress an image (Save writes foo)
java DeltaWriter image.png out.dw  # ... Save writes out.dw
java DeltaReader foo               # view a compressed file
```

The writers take an image file (PNG, JPEG, GIF or BMP), or open a file chooser if
you don't give one, and optionally after it the file to save to. **File > Save**
writes the compressed image to that file, or if none was given to a file called
`foo` in the current folder; the matching reader opens it. In SimpleWriter,
SimpleWriter2, HuffmanWriter, HuffmanWriter2, GenericWriter and PixelWriter,
**File > Decode Check** (off unless switched on) makes Save also decode what it coded and say
whether it comes back the same: Save is faster without it, and if a file doesn't
decode right in its reader, switching it on tells whether the writer or the
reader is at fault.

| Writer | Reader |
|---|---|
| SimpleWriter | SimpleReader |
| SimpleWriter2 | SimpleReader2 |
| HuffmanWriter | HuffmanReader |
| HuffmanWriter2 | HuffmanReader2 |
| GenericWriter | GenericReader |
| GenericWriter2 | GenericReader2 |
| PacketWriter | PacketReader |
| DeltaWriter, DeltaWriter2 | DeltaReader |
| BlockWriter | BlockReader |

GenericWriter and GenericReader are NativeEncoder's NativeWriter and
NativeReader in Java alone (no C library to build). GenericWriter's
**Quantization > Smoothing** smooths the image before it's quantized
(SmoothMapper, the same file as NativeEncoder's: G, G-R and G-B, each with
its own Bilateral and Anisotropic levels, 0 to 10), the
same image to the bit as NativeWriter's and generic_writer.py's; the file
format doesn't change. SimpleWriter2's and
HuffmanWriter's codings in one program (the **Entropy** menu), each with the
least-squares deltas or the average filter (the **Delta** menu), in up to 64
bands. They write and read the same files as NativeWriter and NativeReader, byte
for byte; with the least-squares deltas those are SimpleWriter2's and
HuffmanWriter's files, so GenericReader opens those too. The Entropy menu also
has Huffman tables (neighbour Huffman), HuffmanWriter2's coding (and files),
and Context tables (ContextTables): fixed tables chosen by each delta's
context in place of the context aware coding's adaptive models. A delta's
context is the channel's own: its neighbours' activity (the context aware
coding's buckets) and its second opinion (the median edge detector's distance
from the prediction). Each channel's deltas are counted once by context, the
counts written as tables (how finely chosen by the coded size), and the
deltas rANS coded with them (a table lookup and a multiply a symbol, no
division). No other channel is used, so all the channels and bands decode at
the same time. The files are about 1-8% bigger than context aware's (more
when quantized; smaller than both Huffman codings'), and decode about three
times as fast (Context tables format 'T' 2; GenericReader still reads
version 1, which used the context aware coding's contexts).

GenericWriter and GenericReader also code **deep images**: 16-bit PNGs whose
values have more than 8 bits, such as ArwDemosaic's camera colours (14 bits).
The precision is found from the values (DeepImage), and everything is coded
at it: Color Resolution then drops up to depth - 1 bits, and every coding,
delta type and band count works as for 8 bits. Smoothing works on them in a
square-root domain, where the sensor's noise is about the same at every
brightness (SmoothMapper), so a level does about what it does to an 8-bit
image: on an A7 IV crop at ISO 100, the ISO 100 levels with 3 bits dropped
make the file 38% the size of the lossless one. Smoothing > Levels for the
Camera and ISO sets the levels measured for the camera at the shot's ISO
(SmoothMapper.levelsFor), from the PNG's text entries; so far the A7 IV's,
from its IsoLadder and IsoLadder3 ladders, and the Galaxy S24 Ultra's main
camera (f/1.7) and 5x telephoto (f/3.4) in MotionCam's DNGs, from its
IsoLadder4 and IsoLadder5 ladders. Demosaicer's 8-bit sRGB PNGs (--srgb8)
have their own A7 IV table (LEVELS_BY_ISO_8BIT), measured on --srgb8 frames
from the IsoLadder, IsoLadder3 and IsoLadder6 ladders; it wants more
smoothing than the 16-bit one (at ISO 800, green 3:0 and colour 3:6, against
1:2 and 2:3). Both tables also have rows for the A7 IV's lenses, found
by the PNG's "Lens" entry: the FE 24-105mm F4 G OSS's (IsoLadder and
IsoLadder6) and the Sigma 150-600mm's (IsoLadder3); a PNG from another lens,
or without the entry, gets the camera's rows for any lens. The 8-bit table
also has the Galaxy S24 Ultra's main camera and 5x telephoto (IsoLadder4 and
IsoLadder5). The preview shows camera colours with their white
balance, colour matrix and sRGB curve, from the PNG's text entries. The file
starts with a prefix (DeepImage: 'D', the depth and the PNG's profile, gamma
and text entries), then is the usual format; 8-bit images' files are
unchanged. `java GenericReader file [out.png]` writes the decoded image: a
deep one as a 16-bit PNG with its profile and text entries (byte-identical to
the original when coded losslessly), an 8-bit one as an ordinary PNG.
DeltaEncoder3's generic_writer.py and generic_reader.py and NativeEncoder's
NativeWriter and NativeReader write and read the same deep files, smoothing
included, byte for byte.

A deep image's contexts see its values at about 10 bits: the context aware
coding's models and the Context tables' contexts are worked out from the
deltas, values and predictions shifted right by depth - Color Resolution - 10
bits (DeepImage.contextShift; 4 for a lossless 14-bit image), so their
buckets, which were set for 8-bit sizes, aren't all at the top. On the 14-bit
A7 IV crops the context aware files are 1.1% to 4.6% smaller, the Context
tables' 0.6% to 3% (the neighbour Huffman coding, measured either way,
doesn't gain, so it's unchanged). The prefix is version 2 for these files;
files with a version 1 prefix (coded before) are still read, unshifted.
8-bit images' files don't change.

GenericWriter2 and GenericReader2 are GenericWriter's coding (the
least-squares deltas, context aware) with LS_Writer2's switches, on their own:
no Delta or Entropy menu, and a format of their own (Generic 2, 'G' 2).
DeltaEncoder3's generic_writer2.py and generic_reader2.py and NativeEncoder's
NativeWriter2 and NativeReader2 (each band coded and decoded in C) write and
read the same files, byte for byte.
An 8-bit image is always coded as Y, Co and Cg (YCoCg-R, exact: red, green
and blue become brightness, luma, and two colour differences). Its
**Quantization** menu has Pixel Resolution, Luma Error, a **Co/Cg (chroma)**
submenu (Co/Cg Resolution, Co/Cg Error), Smoothing and Error Correction. The new
ones, each dialog saying what its value means:

- **Luma Error** (0 to 16): each Y value the coder is given (after the
  Smoothing and the Pixel Resolution) comes back within Luma Error of it
  (JPEG-LS's near-lossless, its NEAR). The error is quantized in the coding's
  loop, so the fit and the contexts work from the values the reader will
  rebuild.
- **Co/Cg Resolution** (0 to 10; in the code and the file, the Chroma
  Resolution): Co and Cg made smaller than Y by the same scale as the Pixel
  Resolution (10: half each way, as JPEG's 4:2:0; 0: the same size as Y,
  4:4:4). Its dialog shows the size, such as "50%: 1026 x 1026, of Y's
  2048 x 2048 (4:2:0)".
- **Co/Cg Error** (0 to 40; in the code, chroma_near): the same for Co and
  Cg, in their units (0 to 510). An error of e in each moves R and B by up to
  e and G by up to e / 2, on top of the Luma Error, as its dialog says.

A deep image (16-bit, below) is coded as G, then B-G and R-G from G as
rebuilt, and has **Pixel Error** in place of Luma Error, keeping each of red,
green and blue within it; it has no Chroma. There's no Color Resolution
(dropping low bits): at the same quality it did worse than the errors (see
LS_Writer2's figures below). Format version 3 codes every 8-bit image as Y,
Co and Cg (at Chroma Resolution 0, losslessly, from 1% smaller to 3% larger
than version 2's G, B-G and R-G); GenericReader2 still reads versions 1 and
2, Color Resolutions and all. A slider codes when it's let go (arrow keys at each step), so dragging
stays smooth on big images, and the window's title shows the file's size and
compression rate after each change. **View > Decoded / Original / Error**
choose what's shown, and Ctrl+T switches between the decoded image and the
original, to compare them in place. The error is each colour's, drawn around
mid grey (brighter where the decoded value is too high, darker where too low),
scaled so the largest 1% of errors reach full brightness; the title gives the
scale. It starts at Co/Cg Resolution 10, Luma Error 2, Co/Cg Error 8; with everything at 0 it's
lossless. Apply does the coding (the preview is the image GenericReader2 will
decode, and Apply prints the file's size), and Save writes it; Decode Check
decodes it back. Co and Cg's fits use Y as rebuilt, made their size, and the
fits' windows grow with the errors (Y's radius 10 up to Luma Error 2, then
3 Luma Error + 2; Co and Cg's 28 + Chroma Error). Bands and deep images work as in GenericWriter (a
deep image gets Pixel Error, not Chroma). A deep image's Pixel Error is in its
own values' levels: the slider goes to 16 8-bit levels' worth (16 << (depth -
8)) and starts at 2's worth, and its contexts are shifted as GenericWriter's
are.

Format version 2 stores Pixel Error and Chroma Error as unsigned shorts (a
deep image's go past 255), and codes B-G and R-G less each band's smallest
difference (an int ahead of each), so they start at 0: plus the largest
value, as version 1 did, the fit's constant term was large, and the fit's
ridge penalty on it made a 14-bit image's files 5-10% bigger (8-bit ones
0.07%). With both, a 14-bit image at Pixel Error 128 is 35% smaller than
before, and lossless ones are smaller than GenericWriter's. GenericReader2
still reads version 1.

DeltaMapper.RowFit (the least-squares fit, which every LS coding uses) keeps
its column sums product by product along the row, as the C does, so a row
is added and dropped one product at a time; the windows' sums come from
running sums along the row, and four points are solved side by side, each
with exactly its own operations in their order: the same predictions, bit
for bit, and on a 2048 x 2048 image in 4 or 8 bands GenericWriter2 codes
about 25% faster. Its fit splits each row across the cores only when there
are fewer bands than cores (with more, the bands already use them).

The first channel of each part (G, or Y, or Co), which has no channel before
it for the coding's cross model, mixes in a model of the errors' signs and
sizes around it instead (DeltaMapper.MixedModels.extraContext; off for every
other coder, so their files don't change): about 1% smaller.

On the backyard2 crops (24 frames, 2048 x 2048, ISO 50 to 3200) the files are
7-19% smaller than LS_Writer2's at the same settings, and the same quality.
Against JPEG at the same SSIM (JPEG 4:2:0, qualities 10 to 90): 1.07 times
JPEG's size at Chroma 10, Luma Error 2, Chroma Error 8 (rate 0.076, SSIM
0.982), 1.16 at Pixel Error 3 and Chroma Error 12, 1.16 at 4 and 16, and 1.32
at 6 and 24. At ISO 3200 with Pixel Error 4 the files are smaller than JPEG's
(0.91).

HuffmanWriter2 and HuffmanReader2 have a Huffman coding of their own: the
deltas (least-squares or average, the **Delta** menu) are coded directly, with
no unary strings, by Huffman tables chosen from each delta's neighbours (how big
the deltas already coded to its left and above are), so the file needn't say
which table is used where. In the quietest parts runs of zeros are coded as one
symbol (as in lossless JPEG-LS) and other deltas two at a time. A delta coded
on its own has its sign flipped where its neighbours' (left + above) is
negative, so the tables can give their short codes to the way the
neighbours go (format version 2: about 1-3% smaller with the average deltas,
a few tenths of a percent with least squares). Version 3 adds the context
aware coding's second opinion: how far the median edge detector is from the
prediction (its JPEG-LS gradient level, 0 to 4 either way) picks the tables
too, flips a delta's sign where it's negative and breaks the run mode where
it isn't 0 (about 2% smaller, up to 5% on the finch; the decoder needs the
values for it, so it decodes a pixel at a time as the channel is rebuilt).
Versions 1 and 2 files are still read. Its files are
smaller than HuffmanWriter's on the test photos (7-12% lossless, 1-5% at the
default quantization), and with the average deltas it codes and decodes about
twice as fast. It doesn't use Deflate, so the files don't depend on a zlib.

HuffmanWriter's and GenericWriter's Huffman files (Huffman formats 3 and 4)
don't use Deflate either: their code lengths are coded the same compact way.
HuffmanReader, GenericReader and NativeReader still read the earlier versions
(1 and 2), whose code lengths were Deflated.

## Stand-alone coders

Three small command-line programs, each one file with no GUI, for working
on the entropy coding by itself. They use plain arithmetic coding and simple
predictions, and are written to be read.

```
java LeastSquaresCoder encode in.png out.lsq [radius]
java LeastSquaresCoder decode in.lsq out.png
java LeastSquaresCoder test   in.png [radius]
java HorizontalCoder encode in.png out.hz
java HorizontalCoder decode in.hz out.png
java HorizontalCoder test   in.png
java HorizontalCoder trace  in.png [count]
java HorizontalWriter in.png out.hz [threads]
java HorizontalReader in.hz out.png [original.png] [threads]
java HorizontalWriter2 in.png out.hz2 [threads]
java HorizontalReader2 in.hz2 out.png [original.png] [threads]
java AverageWriter in.png out.av [threads]
java AverageReader in.av out.png [original.png] [threads]
java AverageWriter2 in.png out.av2 [threads]
java AverageReader2 in.av2 out.png [original.png] [threads]
java AverageWriter3 in.png out.av3 [threads]
java AverageReader3 in.av3 out.png [original.png] [threads]
java LeastSquaresWriter in.png out.lsa [threads]
java LeastSquaresReader in.lsa out.png [original.png] [threads]
java LeastSquaresWriter2 in.png out.lsh [threads]
java LeastSquaresReader2 in.lsh out.png [original.png] [threads]
java LeastSquaresWriter3 in.png out.lst [threads]
java LeastSquaresReader3 in.lst out.png [original.png] [threads]
```

**LeastSquaresCoder** predicts each value by a least-squares fit over a
window of the values already coded (radius 5 by default), using the earlier
channels' values too, and codes the errors (size, sign, then the lower bits)
with a 32-bit arithmetic coder and 16 contexts. It's slow, and the files are
well under PNG's on photos (a 16-bit A7 crop: 73% of the PNG).

**HorizontalCoder** predicts each value by the one to its left, so the code
is mostly the arithmetic coder. `trace` prints each symbol's interval, in hex
and as an exact decimal start and length, and the bits it sends.

**HorizontalWriter** and **HorizontalReader** are the same prediction, made
as fast as they can be without becoming hard to follow. Each times its
coding (not the file reading or writing): once to warm up, then three runs,
and prints the average and a compression rate (the coded size / the raw
samples' size; for the Writer, the PNG's too). The Reader checks its result
against the original PNG if given. The image is cut into bands of 256 rows,
and each band's channels are coded on their own (each with its own table of
35 symbols, the error's size and sign together, and a byte-at-a-time range
coder, the lower bits coded in one step), so they're shared out among as
many threads as the computer has. The bands don't depend on the number of
threads, so neither does the file (format HZC7). With the left-only
prediction, the files are about PNG's size on some photos and much bigger on
others (chapel.png: 0.614 against PNG's 0.494).

**HorizontalWriter2** and **HorizontalReader2** are the same with Huffman
coding in place of the range coder: each band's channel is gone through
twice, to count its symbols and then to code them with a canonical Huffman
code (at most 12 bits, its lengths at the stream's start), the lower bits
sent as they are; the reader decodes a symbol with one lookup in a table of
4096 (format HZH1). On chapel.png they code about 2.5 times and decode about
3 times as fast as the range coder, for a file 1% bigger (2.8% on an 8-bit A7
frame, 0.4% on a 16-bit one).

**AverageWriter** and **AverageReader** (range coder, format AVD1),
**AverageWriter2** and **AverageReader2** (Huffman, AVD2) and
**AverageWriter3** and **AverageReader3** (tANS, AVD3, see
LeastSquaresWriter3) are the Horizontal programs with a better prediction,
the average of the pixel to the left and the one above (rounded down, as
PNG's Average filter but on whole samples), and channel differences: in a
colour image R and B are coded as their error less G's error at the same
pixel (the channels' errors move together, with a correlation of about 0.9
to 0.95 on photos), and the reader decodes each band's G first. On five
photos the range coder and tANS give files 9% to 23% smaller than PNG's
(chapel.png 0.382 against PNG's 0.494; ducks.png 0.363 against 0.454; the
average alone, without the differences, 0.555 and 0.494). Huffman is 1% to
11% bigger. The tANS reader decodes about as fast as the Huffman one, and
three times as fast as the range coder (chapel.png, two threads: 0.21 s,
0.19 s, 0.52 s).

**LeastSquaresWriter** and **LeastSquaresReader** (range coder, format LSA1),
and **LeastSquaresWriter2** and **LeastSquaresReader2** (Huffman, LSH1),
put LeastSquaresCoder's prediction and 16 contexts in front of the two
coders, with the same bands (each band's channels together, since a
channel's prediction uses the channels before it) and threads; each has a
table, or a Huffman code, for each channel and context. They time one run:
the prediction is slow (about 0.8 million samples a second on two cores),
though its sums are moved along with the window rather than added up afresh
for each pixel, and its equations solved by Cholesky's method.
On a 1024-pixel crop of chapel.png the range coder gives 0.324 (the
left-only prediction 0.693) and Huffman 0.337, 4.1% bigger; with the better
prediction, Huffman's gap grows (from 1.0% with the left-only prediction),
since more of the symbols are likely enough to deserve less than the one bit
Huffman must spend.

**LeastSquaresWriter3** and **LeastSquaresReader3** (format LST1) are the
same again with tANS coding (tabled asymmetric numeral systems, the coder in
Zstandard): from each band's counts, each channel and context gets shares
of 4096 states, dealt out among the symbols; coding a symbol shifts a few
bits out of the table's state and moves it to one of the symbol's states,
and the reader undoes that with one table lookup and the bits read back, as
a Huffman decoder would. Unlike Huffman it can spend well under a bit on a
likely symbol. The writer codes each band backwards, so the reader can go
forwards. On five photos (crops of 1024 pixels) it matches the range coder
to within 0.3% (chapel 0.3237 against 0.3238; quail 0.2010 against 0.2007,
where Huffman gives 0.2506).

## JPEGs to compare with

`java JpegWriter in out_folder [quality ...] [--444]` makes JPEGs from 8-bit
PNGs (one, or a folder of them, such as Demosaicer's name_srgb8.png files)
with Java's own writer, at each quality (0 to 100, the Independent JPEG
Group's scale; 10, 25, 50 and 75 by default), with optimized Huffman
tables; the colour at half resolution (4:2:0, as most JPEGs), or with
--444 at full resolution. For each it prints, and adds to
out_folder/jpeg_results.csv, its compression rate (the JPEG's size / the
raw samples') and how close it is to the PNG once read back: PSNR, the
largest error in any sample, and SSIM (of the brightness, with the usual
11 x 11 Gaussian window). On an A7 IV frame: quality 25 gives a rate of
0.017 at 30.8 dB (SSIM 0.916), quality 75 0.044 at 33.7 dB (0.971); the
largest errors are 170 to 220 at any quality, from a few sharp coloured
edges.

**LS_Writer** and **LS_Reader** are LeastSquaresWriter3/Reader3
(least-squares prediction, tANS) with GenericWriter's quantizing switches,
done with its code so a setting means the same in both: `java LS_Writer
in.png out.lss [--pixel N] [--colour N] [--smooth B A [B A B A]]` smooths
(SmoothMapper: bilateral and anisotropic levels for all channels, or for G,
G-R and G-B), makes the image smaller (Pixel Resolution 0 to 10, up to half
each way), drops low bits (Colour Resolution), then codes what's left; all
0 is lossless. `java LS_Reader in.lss out.png [original.png]` decodes it,
makes it full size and shifts the bits back as GenericReader does, and given
the original prints, and adds to ls_results.csv beside the PNG, the same
figures as JpegWriter (the same columns as jpeg_results.csv).

**LS_Writer2** and **LS_Reader2** (.ls2 files) are the same with a fourth
switch, as JPEG has: `--chroma N` (0 to 10, 8-bit colour images) turns red,
green and blue into brightness and colour differences (YCoCg-R, exact in
whole numbers) and makes the colour differences smaller (10: half each way,
as JPEG's 4:2:0); Y is coded as one image and Co and Cg as a second,
smaller one. On an A7 IV crop, --chroma 10 alone takes the rate from 0.464
(lossless) to 0.241, at 35.9 dB. `--chroma-colour N` drops N bits from Co
and Cg (as --colour does from Y; the same as it if not given): with
--chroma 10 --colour 2, --chroma-colour 4 takes the rate from 0.134 to
0.106, PSNR from 35.2 to 33.5 dB (beyond 4 the PSNR falls quickly).
`--near N` quantizes inside the coding, as JPEG-LS's near-lossless mode:
each prediction error is rounded to a multiple of 2N + 1, and the coding
goes on with the value as the reader will make it, so every value of Y (or
of all the channels, without --chroma) comes back within N. It beats
dropping bits: on the crop, --near 4 gives 0.147 at 40.5 dB with every value
within 4, where --colour 3 gives 0.185 at 40.5 dB within 7; with --chroma
10 --chroma-colour 4, --near 2 gives 0.0915 at 33.5 dB (SSIM 0.981), within
9% of JPEG's quality 90 (0.0844 at 34.2 dB, SSIM 0.981).
`--chroma-near N` does the same for Co and Cg (in their units, 0 to 510),
and beats dropping their bits too: with --chroma 10 --near 2,
--chroma-near 8 gives 0.0866 at 34.4 dB (SSIM 0.981), as JPEG's quality 90
in size and SSIM, with a better PSNR; --chroma-near 12, 0.0816 at 33.6 dB.
At heavier compression JPEG still leads (quality 75: 0.048 at SSIM 0.962,
where LS_Writer2 needs about 0.06). (These figures are from the fit solved
at every pixel, the "LSS2" files LS_Reader2 still reads.)

LS_Writer2's fit ("LSS3" files) is now made as GenericWriter2's RowFit makes
it, written out plainly (LS_Writer2.Fit), as a readable guide to what the
generic writers do: the window is the 10 rows above (21 columns), so its
sums can be kept per column, each column adding the row just above and
dropping the one 11 rows up as a row starts; a solved pixel's sums are its
columns' sums, moved along from the last; and the equations are solved at
every 4th pixel, the pixels between using those weights. On ten images
(seven test images, A7 IV and phone frames) that's about 3.4 times as fast
to code and decode as solving at every pixel (0.55 µs a pixel against
1.8), with files 1% (lossless) to 5% (--near 4) smaller; GenericWriter2,
with its context mixing arithmetic coder, is still about 5% smaller again,
at about the same speed. Solving at every 4th pixel costs nothing measurable;
leaving out the pixel's own row costs about 2%, which the bigger window
more than makes up.

Its tANS coding gained two things on top (LS_Writer2.context and
symbolOf): the context also counts WW's and NN's errors and the earlier
channels' errors at the pixel, and each error's symbol now carries the bit
just below its top one (67 symbols in place of 35), which isn't even and so
is worth coding; the bits below it are still sent as they are. Together
they make the files about 2% smaller (rates on the ten images: lossless
0.4760, --near 2 0.2318), at the same speed, leaving GenericWriter2 3 to 5%
smaller. Wider context sums, finer context steps, and contexts by the
neighbours' error signs each gave well under 1%.

## Reading raw camera files

ArwReader reads the raw sensor values from a Sony ARW file in Java alone (no
LibRaw): one array of shorts with a value for every pixel well, row by row,
as the camera recorded them (14-bit, black level included), and `colorAt(x, y)`
gives the colour of the filter over each well (RED, GREEN or BLUE). It also
gives the black and white levels and the camera's crop. It reads the A7 IV's
three full-size RAW File Types: Lossless Comp (L) (tiled lossless JPEG),
Uncompressed, and Compressed (Sony's lossy format, also on older cameras,
whose 11-bit values go through the file's tone curve to 14 bits). Its values
match LibRaw's exactly. It also decrypts Sony's private block for the camera's white
balance. `java ArwReader file.ARW [out.raw]` prints what it read, and with
out.raw writes the values as little-endian 16-bit words.

ArwDemosaic turns those values into red, green and blue images of shorts at
the sensor's precision: the black level off, then Malvar, He and Cutler's
gradient-corrected interpolation for each well's two missing colours, over
the camera's crop. By default nothing else is applied: the values are the
camera's own linear colours (0 to 15871 on the A7 IV), which compress best
(white balance alone stretches red and blue by about 2). What's needed to
show them goes into the PNG instead: an ICC profile (the camera's colour
matrix with the white balance folded in, and a linear curve), which
colour-managed programs such as Photoshop use, and text entries with the
camera model, levels, white balance and matrices. --white-balance applies
the white balance to the values; --srgb gives standard sRGB in 16 bits (white
balance, colour matrix and sRGB curve; within 0.01% of LibRaw's levels), and
--srgb8 the same rounded to 8 bits, as a JPEG holds (for comparing with
JPEGs: at 8 bits the sRGB curve matters, since linear values would leave
the shadows a handful of levels). The
colour matrix is in a table by camera model: Sony's cameras, from LibRaw's
table (a model takes the first entry its name starts with, as in LibRaw).
Without a matrix there's no profile, and the camera's colours look green and
dark in any program; --srgb then stops with a message.
`java ArwDemosaic file.ARW out.png [--white-balance | --srgb | --srgb8]`
writes a 16-bit-per-channel PNG (linear values times 4), or 8 bits for
--srgb8.

Both readers also give how the shot was taken (Exif: the ISO, exposure
time, f-number, focal lengths, sensor and lens), and the PNGs carry it as
text entries ("ISO", "Exposure time", "F-number", "Focal length", "Focal
length (35 mm film)", "Sensor", "Lens", "Lens range", such as 24-105 mm,
f/4, from EXIF LensSpecification): GenericWriter sets its smoothing from
the camera, sensor, lens and ISO (SmoothMapper.levelsForShot), and a table
entry can be limited to a range of exposure times, f-numbers and focal
lengths, the narrowest entry that holds the shot used. The lens (EXIF LensModel, which Sony
writes) tells an interchangeable lens camera's lenses apart; "Sensor" names
a phone's camera unit (its sensor and fixed lens, such as "main camera" or
"5x telephoto"), found from its f-number and focal length (Exif.SENSORS),
and for an older PNG without the entry the writers find it the same way. MotionCam writes a
phone camera's focal length in 35 mm film terms as its focal length, and no
35 mm figure; for the phones DngReader knows (so far the Galaxy S24 Ultra's
four cameras, told apart by their f-numbers: Exif.SENSORS), both are put right, as the
phone's own camera app writes them, and the PNG's "DNG focal length" entry
keeps the figure as written.

DngReader and DngDemosaic do the same for DNG files (phones, many cameras,
Adobe's DNG Converter), again in Java alone. DngReader reads a colour mosaic
(such as MotionCam's) or linear raw, already demosaiced by the camera (such
as a Samsung phone's Pro mode), stored uncompressed (8, 16 or packed bits)
or as lossless JPEG in strips or tiles; lossy JPEG and JPEG XL DNGs are
refused. It puts the values in standard form, as the DNG specification
says: the linearization table, the black levels (with their repeat pattern
and row and column deltas) taken off, and the lens shading maps of
OpcodeList2 (GainMap) applied, which phones use for their dark corners;
then scaled by a power of 2 to a full scale of up to 14 bits, so the gains
add no rounding. Without gain maps they're the file's values exactly. The
white balance (AsShotNeutral) and the colour matrix (ColorMatrix, for D65
if there's one, with CameraCalibration and AnalogBalance) come from the file
itself, so no table of cameras is needed. DngDemosaic demosaics a mosaic
with ArwDemosaic's own code (both readers are MosaicMappers), takes linear raw
as it is, and writes the same three PNGs with a profile and text entries,
for GenericWriter's deep images: `java DngDemosaic file.dng out.png
[--white-balance | --srgb | --srgb8]`; `java DngReader file.dng` prints what it read.
On a MotionCam and a Samsung DNG, the values read match LibRaw's exactly
(the MotionCam's with the same gain maps applied), and the sRGB images are
within 0.2% of LibRaw's levels (the Samsung's, with no demosaicing, 82 dB
from it). Both readers give the file's Orientation tag; ArwDemosaic and
DngDemosaic write the image as stored, Demosaicer turns it upright.

Demosaicer does both, ARW and DNG, in windows or from the command line, a
file or a folder at a time. `java Demosaicer [file]` opens a raw file (or
asks what to do) and shows it upright in sRGB; File > Save... asks which of
the four outputs to write, whether to turn it upright, and where; File >
Convert Folder... converts every ARW and DNG in a folder the same way, in a
window that shows how far it has got. `java Demosaicer in out
[--white-balance | --srgb | --srgb8] [--as-stored]` does it without windows:
in a raw file or a folder, out a PNG or a folder (name.png, name_wb.png,
name_srgb.png or name_srgb8.png for each raw file); upright unless
--as-stored.
